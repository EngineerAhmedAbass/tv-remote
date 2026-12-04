package com.tvremote.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * تليفزيونات سامسونج (Tizen، من 2016 وطالع) — نفس الطريقة اللي SmartThings بيستخدمها:
 * WebSocket على 8002 (wss، من 2018) أو 8001 (ws، الأقدم).
 *
 * أول مرة التليفزيون بيطلّع رسالة "السماح بالجهاز؟" — بتوافق بريموت التليفزيون، وهو بيدّينا
 * token بنحفظه عشان مايسألش تاني. الصوت بنقرأه ونظبطه من UPnP (بورت 9197).
 */
final class SamsungClient implements Remote {

    static final int PORT_WS = 8001, PORT_WSS = 8002;

    /** أيقونات التطبيقات (التليفزيون بيبعتها base64)؛ MainActivity.tvIcon بيقدّمها للواجهة. */
    static final Map<String, byte[]> ICONS = new ConcurrentHashMap<>();

    private final TvClient.Listener listener;
    private final LgClient.Events events;
    private final String phoneName;
    private volatile String token;
    private volatile Ws ws;
    private volatile boolean connected;
    private volatile String host;
    private volatile boolean imeOpen;
    private volatile Boolean playing;
    private volatile boolean volUpnp = true;
    private volatile int volume = -1;
    private volatile boolean muted;
    private final Map<String, Integer> appTypes = new ConcurrentHashMap<>();
    private volatile JSONArray apps = new JSONArray();
    private volatile long appsEmitAt;

    SamsungClient(String token, String phoneName, TvClient.Listener listener, LgClient.Events events) {
        this.token = token;
        this.phoneName = phoneName;
        this.listener = listener;
        this.events = events;
    }

    private void log(String s) {
        events.onLgLog("samsung: " + s);
    }

    // ------------------------------------------------------------------ info

    /** وصف التليفزيون من http://IP:8001/api/v2/ — null لو مش سامسونج. */
    static JSONObject info(String host, int timeout) {
        try {
            JSONObject o = new JSONObject(http("GET", "http://" + host + ":" + PORT_WS + "/api/v2/", null, null, timeout));
            JSONObject d = o.optJSONObject("device");
            String all = o.toString().toLowerCase(java.util.Locale.US);
            if (d == null && !all.contains("samsung")) return null;
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** اسم التليفزيون للبحث ("[TV] Samsung Q60" ← "Samsung Q60"). */
    static String niceName(JSONObject info) {
        JSONObject d = info == null ? null : info.optJSONObject("device");
        String n = d != null ? d.optString("name", "") : info == null ? "" : info.optString("name", "");
        n = n.replace("[TV]", "").replace("&quot;", "\"").trim();
        return n.isEmpty() ? "Samsung TV" : n;
    }

    // --------------------------------------------------------------- connect

    @Override
    public void runRemote(String host) throws IOException {
        this.host = host;
        JSONObject inf = info(host, 3000);
        JSONObject dev = inf == null ? null : inf.optJSONObject("device");
        String model = dev == null ? "" : dev.optString("modelName", "");
        if (dev != null) {
            String mac = dev.optString("wifiMac", "");
            if (mac.matches("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}")) events.onLgMac(mac);
            log("info: " + model + " power=" + dev.optString("PowerState", "?") + " tokenAuth=" + dev.optString("TokenAuthSupport", "?"));
        }
        boolean tlsFirst = dev == null || !"false".equalsIgnoreCase(dev.optString("TokenAuthSupport", "true"));
        String name = Ws.base64(phoneName.getBytes(Proto.UTF8));
        String path = "/api/v2/channels/samsung.remote.control?name=" + name;
        String tokenPart = token == null || token.isEmpty() ? "" : "&token=" + token;
        String[] urls = tlsFirst
                ? new String[]{"wss://" + host + ":" + PORT_WSS + path + tokenPart, "ws://" + host + ":" + PORT_WS + path}
                : new String[]{"ws://" + host + ":" + PORT_WS + path, "wss://" + host + ":" + PORT_WSS + path + tokenPart};
        Ws w = null;
        IOException last = null;
        for (String u : urls) {
            try {
                w = Ws.connect(u, 5000);
                log("websocket " + u.substring(0, u.indexOf('/', 6)) + " OK");
                break;
            } catch (IOException e) {
                last = e;
                log("websocket " + u.substring(0, u.indexOf('/', 6)) + " failed: " + e);
            }
        }
        if (w == null) throw last;
        ws = w;
        try {
            waitForAccept(w);
            connected = true;
            listener.onConnected("Samsung", model.isEmpty() ? "Smart TV" : model);
            if (dev != null && dev.has("PowerState")) listener.onPower("on".equalsIgnoreCase(dev.optString("PowerState")));
            else listener.onPower(true);
            emit("ed.installedApp.get", null);
            refreshVolume(0);
            w.setTimeout(25000);
            while (true) {
                String text;
                try {
                    text = w.readText();
                } catch (SocketTimeoutException e) {
                    w.ping(); // الاتصال ساكت: نتأكد إنه لسه عايش
                    continue;
                }
                onMessage(text);
            }
        } finally {
            boolean was = connected;
            connected = false;
            ws = null;
            w.close();
            if (was) listener.onDisconnected("");
        }
    }

    /** بنستنى "ms.channel.connect" — لو الرسالة ظهرت على التليفزيون بنقول للمستخدم يوافق. */
    private void waitForAccept(Ws w) throws IOException {
        long end = System.currentTimeMillis() + 45000;
        boolean prompted = false;
        w.setTimeout(2500);
        while (true) {
            String text;
            try {
                text = w.readText();
            } catch (SocketTimeoutException e) {
                if (System.currentTimeMillis() > end) throw new LgClient.RejectedException(L.t("محدش وافق على الرسالة اللي على التليفزيون"));
                if (!prompted) {
                    prompted = true;
                    log("waiting for the user to allow this phone on the TV");
                    events.onLgPrompt();
                    w.setTimeout(5000);
                }
                continue;
            }
            JSONObject m;
            try {
                m = new JSONObject(text);
            } catch (JSONException e) {
                continue;
            }
            String ev = m.optString("event");
            if ("ms.channel.connect".equals(ev)) {
                JSONObject d = m.optJSONObject("data");
                String t = d == null ? "" : d.optString("token", "");
                if (!t.isEmpty() && !t.equals(token)) {
                    token = t;
                    events.onLgKey(t);
                    log("got token");
                } else if (prompted) {
                    events.onLgKey(token == null ? "" : token); // يقفل رسالة "وافق" في الواجهة
                }
                return;
            }
            if ("ms.channel.unauthorized".equals(ev) || "ms.channel.timeOut".equals(ev)) {
                token = null;
                throw new LgClient.RejectedException(L.t("التليفزيون رفض الموبايل"));
            }
        }
    }

    // ------------------------------------------------------------ messages

    private void onMessage(String text) {
        JSONObject m;
        try {
            m = new JSONObject(text);
        } catch (JSONException e) {
            return;
        }
        String ev = m.optString("event");
        if ("ed.installedApp.get".equals(ev)) {
            JSONObject d = m.optJSONObject("data");
            JSONArray list = d == null ? null : d.optJSONArray("data");
            if (list == null) return;
            JSONArray out = new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                JSONObject a = list.optJSONObject(i);
                if (a == null) continue;
                String id = a.optString("appId");
                if (id.isEmpty()) continue;
                appTypes.put(id, a.optInt("app_type", 2));
                String iconUrl = ICONS.containsKey(iconUrl(id)) ? iconUrl(id) : "";
                try {
                    out.put(new JSONObject().put("id", id).put("title", a.optString("name", id)).put("icon", iconUrl));
                } catch (JSONException ignored) { }
                String path = a.optString("icon", "");
                if (!path.isEmpty() && iconUrl.isEmpty()) {
                    try {
                        emit("ed.apps.icon", new JSONObject().put("iconPath", path));
                    } catch (Exception ignored) { }
                }
            }
            apps = out;
            log(out.length() + " apps");
            events.onLgApps(out);
        } else if ("ed.apps.icon".equals(ev)) {
            JSONObject d = m.optJSONObject("data");
            if (d == null) return;
            String path = d.optString("iconPath", ""), b64 = d.optString("imageBase64", "");
            if (b64.isEmpty()) return;
            Matcher mm = Pattern.compile("/(\\w[\\w.]*)/[^/]*$").matcher(path);
            if (!mm.find()) return;
            String id = mm.group(1);
            try {
                ICONS.put(iconUrl(id), unbase64(b64));
            } catch (RuntimeException e) {
                return;
            }
            JSONArray list = apps;
            for (int i = 0; i < list.length(); i++) {
                JSONObject a = list.optJSONObject(i);
                if (a != null && id.equals(a.optString("id"))) {
                    try { a.put("icon", iconUrl(id)); } catch (JSONException ignored) { }
                }
            }
            // الأيقونات بتيجي ورا بعض: نحدّث الواجهة مرة كل شوية مش مع كل واحدة
            long now = System.currentTimeMillis();
            if (now - appsEmitAt > 600) {
                appsEmitAt = now;
                events.onLgApps(list);
            } else {
                final JSONArray l = list;
                new Thread(new Runnable() {
                    public void run() {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) { }
                        if (System.currentTimeMillis() - appsEmitAt > 600) {
                            appsEmitAt = System.currentTimeMillis();
                            events.onLgApps(l);
                        }
                    }
                }).start();
            }
        } else if ("ms.remote.imeStart".equals(ev)) {
            imeOpen = true;
        } else if ("ms.remote.imeEnd".equals(ev)) {
            imeOpen = false;
        } else if (!ev.isEmpty() && !ev.startsWith("ed.edenTV") && !"ms.channel.clientConnect".equals(ev)
                && !"ms.channel.clientDisconnect".equals(ev)) {
            log("event " + ev);
        }
    }

    static byte[] unbase64(String s) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(s.length() * 3 / 4);
        int acc = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26 : c >= '0' && c <= '9' ? c - '0' + 52
                    : c == '+' || c == '-' ? 62 : c == '/' || c == '_' ? 63 : -1;
            if (v < 0) continue; // = ومسافات وسطور
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                o.write((acc >> bits) & 0xFF);
            }
        }
        return o.toByteArray();
    }

    private String iconUrl(String appId) {
        return "http://" + host + ":" + PORT_WS + "/__icon/" + appId + ".png";
    }

    private void emit(String event, JSONObject data) throws IOException {
        try {
            JSONObject p = new JSONObject().put("event", event).put("to", "host");
            if (data != null) p.put("data", data);
            send(new JSONObject().put("method", "ms.channel.emit").put("params", p));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private void send(JSONObject o) throws IOException {
        Ws w = ws;
        if (w == null) throw new IOException(L.t("مش متوصل"));
        w.sendText(o.toString());
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public void disconnect() {
        Ws w = ws;
        if (w != null) w.close();
    }

    // ---------------------------------------------------------------- keys

    private static final Map<Integer, String> KEYS = new java.util.HashMap<>();

    static {
        Object[][] k = {
                {3, "KEY_HOME"}, {4, "KEY_RETURN"}, {19, "KEY_UP"}, {20, "KEY_DOWN"}, {21, "KEY_LEFT"},
                {22, "KEY_RIGHT"}, {23, "KEY_ENTER"}, {24, "KEY_VOLUP"}, {25, "KEY_VOLDOWN"}, {164, "KEY_MUTE"},
                {26, "KEY_POWER"}, {82, "KEY_MENU"}, {176, "KEY_MENU"}, {126, "KEY_PLAY"}, {127, "KEY_PAUSE"},
                {86, "KEY_STOP"}, {89, "KEY_REWIND"}, {90, "KEY_FF"}, {88, "KEY_REWIND"}, {87, "KEY_FF"},
                {166, "KEY_CHUP"}, {167, "KEY_CHDOWN"}, {178, "KEY_SOURCE"}, {172, "KEY_GUIDE"}, {165, "KEY_INFO"},
                {183, "KEY_RED"}, {184, "KEY_GREEN"}, {185, "KEY_YELLOW"}, {186, "KEY_CYAN"}, {111, "KEY_EXIT"},
                {229, "KEY_PRECH"}, {175, "KEY_CAPTION"}, {243, "KEY_HDMI1"}, {244, "KEY_HDMI2"},
                {245, "KEY_HDMI3"}, {246, "KEY_HDMI4"},
        };
        for (Object[] p : k) KEYS.put((Integer) p[0], (String) p[1]);
        for (int i = 0; i <= 9; i++) KEYS.put(7 + i, "KEY_" + i);
    }

    @Override
    public void sendKey(int keyCode, int direction) throws IOException {
        if (!connected) throw new IOException(L.t("مش متوصل"));
        String k;
        if (keyCode == 85) { // تشغيل/إيقاف: سامسونج مالهاش زرار واحد للاتنين
            boolean pause = playing == null || playing;
            k = pause ? "KEY_PAUSE" : "KEY_PLAY";
            playing = !pause;
        } else if (keyCode == 66) {
            if (imeOpen) {
                remote("SendInputEnd", null, null);
                return;
            }
            k = "KEY_ENTER";
        } else if (keyCode == 62) {
            sendText(" ");
            return;
        } else {
            k = KEYS.get(keyCode);
        }
        if (k == null) return;
        if (keyCode == 126) playing = true;
        if (keyCode == 127) playing = false;
        String cmd = direction == TvClient.START_LONG ? "Press" : direction == TvClient.END_LONG ? "Release" : "Click";
        remote("SendRemoteKey", cmd, k);
        if (keyCode == 24 || keyCode == 25 || keyCode == 164) refreshVolume(250);
    }

    private void remote(String type, String cmd, String data) throws IOException {
        try {
            JSONObject p = new JSONObject().put("TypeOfRemote", type);
            if (cmd != null) p.put("Cmd", cmd);
            if (data != null) p.put("DataOfCmd", data).put("Option", "false");
            send(new JSONObject().put("method", "ms.remote.control").put("params", p));
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** الكتابة بتوصل لما خانة كتابة تكون مفتوحة على التليفزيون. */
    @Override
    public void sendText(String text) throws IOException {
        if (!connected) throw new IOException(L.t("مش متوصل"));
        remote("SendInputString", Ws.base64(text.getBytes(Proto.UTF8)), "base64");
    }

    // -------------------------------------------------------------- launch

    @Override
    public void launch(String link) throws IOException {
        try {
            String yt = LgClient.youtubeId(link);
            JSONObject d;
            if (link.startsWith("lg:") || link.startsWith("sam:")) {
                String id = link.substring(link.indexOf(':') + 1);
                Integer t = appTypes.get(id);
                d = new JSONObject().put("appId", id).put("action_type", t != null && t == 4 ? "NATIVE_LAUNCH" : "DEEP_LINK");
            } else if (yt != null) {
                d = new JSONObject().put("appId", "111299001912").put("action_type", "DEEP_LINK").put("metaTag", "v=" + yt);
            } else if (link.startsWith("http")) {
                d = new JSONObject().put("appId", "org.tizen.browser").put("action_type", "NATIVE_LAUNCH").put("metaTag", link);
            } else {
                d = new JSONObject().put("appId", link).put("action_type", "DEEP_LINK");
            }
            emit("ed.apps.launch", d);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // -------------------------------------------------------------- volume (UPnP)

    private static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";

    private void refreshVolume(final long delay) {
        if (!volUpnp) return;
        final String h = host;
        new Thread(new Runnable() {
            public void run() {
                try {
                    if (delay > 0) Thread.sleep(delay);
                    String v = soap(h, "GetVolume", "<Channel>Master</Channel>");
                    String mu = soap(h, "GetMute", "<Channel>Master</Channel>");
                    Matcher a = Pattern.compile("<CurrentVolume>(\\d+)</CurrentVolume>").matcher(v);
                    Matcher b = Pattern.compile("<CurrentMute>(\\d)</CurrentMute>").matcher(mu);
                    if (!a.find()) return;
                    volume = Integer.parseInt(a.group(1));
                    muted = b.find() && "1".equals(b.group(1));
                    if (connected) listener.onVolume(volume, 100, muted);
                } catch (Exception e) {
                    volUpnp = false; // التليفزيون ده مابيدعمش UPnP: زراير الصوت بس
                    log("no UPnP volume: " + e);
                }
            }
        }, "samvol").start();
    }

    /** الصوت لرقم معيّن (من الـ slider). */
    void setVolume(int level) throws IOException {
        level = Math.max(0, Math.min(100, level));
        if (!volUpnp) throw new TvClient.UserNotice(L.t("التليفزيون ده مش بيسمح نحدد الصوت برقم — استخدم + و −"));
        soap(host, "SetVolume", "<Channel>Master</Channel><DesiredVolume>" + level + "</DesiredVolume>");
        refreshVolume(150);
    }

    private static String soap(String host, String action, String args) throws IOException {
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:" + action + " xmlns:u=\"" + RC + "\">"
                + "<InstanceID>0</InstanceID>" + args + "</u:" + action + "></s:Body></s:Envelope>";
        return http("POST", "http://" + host + ":9197/upnp/control/RenderingControl1", body,
                "\"" + RC + "#" + action + "\"", 3000);
    }

    private static String http(String method, String url, String body, String soapAction, int timeout) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setRequestMethod(method);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                if (soapAction != null) c.setRequestProperty("SOAPACTION", soapAction);
                OutputStream o = c.getOutputStream();
                o.write(body.getBytes(Proto.UTF8));
                o.close();
            }
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 1_000_000) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
