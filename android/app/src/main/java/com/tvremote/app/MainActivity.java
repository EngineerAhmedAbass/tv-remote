package com.tvremote.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.Settings;
import android.view.View;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * ريموت للتليفزيون: الواجهة HTML (من public/) جوه WebView،
 * والاتصال بالتليفزيون من هنا (TvClient) عن طريق الواي فاي.
 */
public class MainActivity extends Activity {

    private static final String SERVICE = "_androidtvremote2._tcp.";
    // آخر نسخة بتترفع هنا من GitHub Actions (.github/workflows/android.yml)
    private static final String RELEASE = "https://github.com/EngineerAhmedAbass/tv-remote/releases/download/latest/";

    private volatile String updateApk;
    private volatile String updateSha256; // من version.json (لو موجود): التحقق من الـ APK قبل التثبيت
    private volatile int updateCode;
    private volatile boolean downloading;
    private Uri pendingInstall;
    private long lastCheck;

    private WebView web;
    private volatile boolean destroyed; // اتقفلت الـ Activity: emit() ماينفعش يكلم الـ WebView
    private volatile int volumeEpoch; // كل طلب صوت جديد بيلغي خطوات الصوت القديمة
    private SharedPreferences prefs;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final ExecutorService worker = Executors.newCachedThreadPool();

    // للإشعار (RemoteService)
    static volatile MainActivity live;
    static volatile long lastUse;
    static volatile String nName = "";
    static volatile String nState = "";
    static volatile int nVolume = -1;
    static volatile boolean nMuted;

    // مفتاح الأمان بتاع Android TV (واحد لكل الأجهزة)
    private volatile ClientIdentity ident;
    private String phoneName = "";

    // كل الأجهزة اللي في التابات (لحد 4)، والجهاز اللي تابه مفتوح
    static final int MAX_TABS = 4;
    private final java.util.LinkedHashMap<String, Dev> devs = new java.util.LinkedHashMap<>();
    private volatile Dev active;
    private volatile Dev pairing;
    private volatile TvClient pairingClient; // الـ client اللي عمله pairStart (مش d.client اللي ممكن يتغير)

    // نسخة من بيانات الجهاز المفتوح (باقي الكود بيستخدمها)
    private volatile Remote remote;
    private volatile String kind = "";   // "atv" أو "lg" أو "rcv" (ريسيفر دش)
    private volatile String host;
    private volatile String hostName = "";
    private volatile boolean resumed;
    private volatile long wakeUntil;   // بعد أمر التشغيل بنحاول نوصل بسرعة لحد ما التليفزيون يقوم

    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicast;
    private final Set<String> found = Collections.synchronizedSet(new HashSet<String>());
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving;
    private int resolveId; // رقم الـ resolve الحالي، عشان الرد المتأخر من واحد اتلغى مايأثرش

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        live = this;
        // لو التطبيق قفل فجأة: نحفظ السبب ونعرضه في سجل التشخيص المرة الجاية
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    String trace = sw.toString();
                    if (trace.length() > 3000) trace = trace.substring(0, 3000);
                    String when = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
                    prefs.edit().putString("lastCrash", when + " " + versionName() + " [" + t.getName() + "]\n" + trace).commit();
                } catch (Throwable ignored) { }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
        LgClient.signedRejected = prefs.getBoolean("lgUnsigned", false);
        TvClient.LOG = new TvClient.Logger() {
            public void log(String line) { onLgLog(line); }
        };
        loadLanguage();

        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(11, 13, 18));
        web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient() {
            // أيقونات تطبيقات LG جاية من التليفزيون نفسه (http أو https بشهادة موقّعة
            // من نفسه)، والـ WebView بيرفضها؛ فبنجيبها إحنا من Java
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, android.webkit.WebResourceRequest req) {
                android.webkit.WebResourceResponse r = tvIcon(req.getUrl());
                return r != null ? r : super.shouldInterceptRequest(v, req);
            }
        });
        web.addJavascriptInterface(new Bridge(), "TV");
        web.loadUrl("file:///android_asset/index.html");
        takeShareIntent(getIntent());
        RemoteWidget.updateAll(this); // التطبيق شغال: زراير الويدجت تيجي هنا على طول
        handleWidgetIntent(getIntent());

        worker.execute(new Runnable() {
            public void run() {
                try {
                    phoneName = (Build.MANUFACTURER + " " + Build.MODEL).trim();
                    ident = ClientIdentity.load();
                    phoneName = nameFor(ident);
                    onLgLog("phone id: " + ident.id);
                    kick(); // أي جهاز Android TV كان مستني المفتاح
                    emit(obj("type", "ready"));
                } catch (Exception e) {
                    onLgLog("phone key failed: " + e);
                    emit(obj("type", "error", "msg", L.t("مشكلة في تجهيز مفتاح الأمان: ") + e));
                }
            }
        });
    }

    private final java.util.Map<String, byte[]> iconCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, byte[]>(32, .75f, true) {
                protected boolean removeEldestEntry(java.util.Map.Entry<String, byte[]> e) { return size() > 60; }
            });

    /** صورة من تليفزيون على الشبكة المحلية (أيقونات LG)، أو null لو اللينك مش كده. */
    private android.webkit.WebResourceResponse tvIcon(Uri u) {
        String sc = u.getScheme(), h = u.getHost();
        if (h == null || !("http".equals(sc) || "https".equals(sc)) || !isLocalIp(h)) return null;
        String url = u.toString();
        byte[] data = SamsungClient.ICONS.get(url); // أيقونات سامسونج جت من التليفزيون نفسه
        if (data == null) data = iconCache.get(url);
        String type = "image/png";
        if (data == null) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                if (c instanceof javax.net.ssl.HttpsURLConnection) {
                    javax.net.ssl.HttpsURLConnection hc = (javax.net.ssl.HttpsURLConnection) c;
                    hc.setSSLSocketFactory(TlsTrust.trustAllContext(null, null).getSocketFactory());
                    hc.setHostnameVerifier(new javax.net.ssl.HostnameVerifier() {
                        public boolean verify(String host, javax.net.ssl.SSLSession s) { return true; }
                    });
                }
                c.setConnectTimeout(3000);
                c.setReadTimeout(4000);
                if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
                if (c.getContentType() != null && c.getContentType().startsWith("image/")) type = c.getContentType();
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bo.size() < 2_000_000) bo.write(buf, 0, n);
                data = bo.toByteArray();
                iconCache.put(url, data);
            } catch (Exception e) {
                onLgLog("icon failed: " + url + " " + e);
                // 404 بدل ما الـ WebView يحاول هو ويفضل مستني: الواجهة بتحط أول حرف
                return new android.webkit.WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                        null, new java.io.ByteArrayInputStream(new byte[0]));
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return new android.webkit.WebResourceResponse(type, null, new java.io.ByteArrayInputStream(data));
    }

    private static boolean isLocalIp(String h) {
        if (!h.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) return false;
        if (h.startsWith("192.168.") || h.startsWith("10.")) return true;
        if (h.startsWith("172.")) {
            int b = Integer.parseInt(h.split("\\.")[1]);
            return b >= 16 && b <= 31;
        }
        return false;
    }

    /** اسم الموبايل قدام التليفزيون: الموديل + جزء من رقمه المميز (لو موبايلين نفس الموديل). */
    private static String nameFor(ClientIdentity id) {
        String n = (Build.MANUFACTURER + " " + Build.MODEL).trim();
        return id.id.length() >= 4 ? n + " (" + id.id.substring(0, 4) + ")" : n;
    }

    // ------------------------------------------------------------- Share / Cast

    private volatile String pendingShare; // لينك جه من «مشاركة» ولسه الواجهة ماخدتهوش

    static final int REQ_VOICE = 42;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_VOICE || resultCode != RESULT_OK || data == null) return;
        java.util.ArrayList<String> r = data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
        if (r != null && !r.isEmpty()) emit(obj("type", "voice", "text", r.get(0)));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (takeShareIntent(intent)) emit(obj("type", "share"));
        handleWidgetIntent(intent);
    }

    // ------------------------------------------------------------------ Widget

    /** آخر وقت الويدجت اتداس فيه + دقيقتين: الاتصال يفضل صاحي حتى والتطبيق في الخلفية. */
    private volatile long widgetUntil;
    private volatile int pendingWidgetKey;
    private volatile long pendingWidgetAt;

    boolean widgetAwake() {
        return System.currentTimeMillis() < widgetUntil;
    }

    int deviceCount() {
        synchronized (devs) {
            return devs.size();
        }
    }

    /** الويدجت فتح التطبيق (كان مقفول): ننفذ الزرار ونرجع ورا من غير ما نظهر. */
    private void handleWidgetIntent(Intent intent) {
        if (intent == null || !RemoteWidget.ACTION_OPEN_KEY.equals(intent.getAction())) return;
        int code = intent.getIntExtra("code", 0);
        setIntent(new Intent(this, MainActivity.class)); // منكررش الزرار لو الـ activity اتعملت تاني
        moveTaskToBack(true);
        overridePendingTransition(0, 0);
        widgetKey(code);
    }

    /** زرار من الويدجت. */
    void widgetKey(final int code) {
        runOnUiThread(new Runnable() {
            public void run() {
                long now = System.currentTimeMillis();
                lastUse = now;
                widgetUntil = now + 120000;
                handler.removeCallbacks(idleDisconnect);
                if (!resumed) handler.postDelayed(idleDisconnect, 121000);
                if (code == RemoteWidget.NEXT_DEVICE) {
                    nextDevice();
                    return;
                }
                if (code == 0) return;
                Remote r = remote;
                Dev d = active;
                if ((r != null && r.isConnected()) || (code == 26 && wakesByWifi(kind))) {
                    keyDirect(code, TvClient.SHORT); // متوصل (أو LG مقفول: بنشغله بالواي فاي)
                    return;
                }
                // مش متوصل: نوصل ونبعت الزرار أول ما الاتصال يجهز
                pendingWidgetKey = code;
                pendingWidgetAt = now;
                onLgLog("widget: key " + code + " waits for connection");
                if (d != null) d.start("");
                kick();
            }
        });
    }

    /** الاتصال جهز: لو فيه زرار من الويدجت مستني (آخر 15 ثانية) نبعته. */
    private void flushWidgetKey(final boolean lg) {
        final int code = pendingWidgetKey;
        if (code == 0) return;
        pendingWidgetKey = 0;
        if (System.currentTimeMillis() - pendingWidgetAt > 15000) return;
        // LG: زراير الأسهم بتستنى socket الزراير (نص ثانية تقريبًا بعد الاتصال)
        handler.postDelayed(new Runnable() {
            public void run() { keyDirect(code, TvClient.SHORT); }
        }, lg ? 700 : 150);
    }

    /** الحالة اللي بتتعرض على الساعة. */
    String wearState() {
        try {
            JSONArray list = new JSONArray();
            for (Dev d : devList()) {
                list.put(new JSONObject().put("host", d.host).put("name", d.name).put("kind", d.kind).put("state", d.state));
            }
            Dev a = active;
            return new JSONObject().put("app", "open").put("lang", "en".equals(L.lang) ? "en" : "ar")
                    .put("host", a == null ? "" : a.host)
                    .put("name", a == null ? "" : a.name)
                    .put("kind", a == null ? "" : a.kind)
                    .put("state", a == null ? "offline" : a.state)
                    .put("vol", a == null ? -1 : a.volume)
                    .put("max", a == null ? 100 : a.volMax)
                    .put("devices", list).toString();
        } catch (Exception e) {
            return "{\"app\":\"open\"}";
        }
    }

    /** الساعة اختارت جهاز. */
    void wearPick(final String h) {
        runOnUiThread(new Runnable() {
            public void run() {
                Dev d;
                synchronized (devs) {
                    d = devs.get(h);
                }
                if (d == null || d == active) return;
                setActive(d);
                d.start("");
                kick();
            }
        });
    }

    /**
     * فتح تطبيق برقمه (package) على Android TV. رابط market://launch مش بيشتغل على كل
     * الأجهزة (على Mi Box بيفضل في المتجر)، فبنجرب كذا شكل ونتأكد من التطبيق اللي
     * اتفتح فعلًا (التليفزيون بيبلّغ بيه)، ونفتكر الشكل اللي اشتغل لكل تطبيق.
     */
    private void launchPackage(final Dev d, final TvClient c, final String pkg) {
        lastUse = System.currentTimeMillis();
        final String[] forms = {
                "market://launch?id=" + pkg,
                "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LEANBACK_LAUNCHER;package=" + pkg + ";end",
                "android-app://" + pkg,
                "intent:#Intent;action=android.intent.action.MAIN;category=android.intent.category.LAUNCHER;package=" + pkg + ";end",
        };
        final int saved = prefs.getInt("lfmt:" + pkg, -1);
        final boolean adb = prefs.getBoolean("adbOk:" + d.host, false);
        new Thread(new Runnable() {
            public void run() {
                if (adb) {
                    Adb a = null;
                    try {
                        a = adbConnect(d.host);
                        a.launch(pkg);
                        onLgLog("launch " + pkg + ": via adb");
                        return;
                    } catch (IOException e) {
                        onLgLog("launch " + pkg + " via adb failed: " + e);
                    } finally {
                        if (a != null) a.close();
                    }
                }
                java.util.List<Integer> order = new java.util.ArrayList<>();
                if (saved >= 0 && saved < forms.length) order.add(saved);
                for (int i = 0; i < forms.length; i++) if (i != saved) order.add(i);
                for (int i : order) {
                    if (!c.isConnected()) return;
                    try {
                        c.launch(forms[i]);
                    } catch (IOException e) {
                        onLgLog("launch " + pkg + " form " + i + " failed: " + e);
                        continue;
                    }
                    // نستنى التليفزيون يقول إيه اللي مفتوح
                    for (int t = 0; t < 14; t++) {
                        try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                        if (pkg.equals(d.app)) {
                            onLgLog("launch " + pkg + ": opened with form " + i);
                            if (i != saved) prefs.edit().putInt("lfmt:" + pkg, i).apply();
                            return;
                        }
                    }
                    onLgLog("launch " + pkg + ": form " + i + " did not open it (now: " + d.app + ")");
                }
                emit(obj("type", "error", "msg", L.t("التطبيق مش راضي يفتح من الريموت — اتأكد إنه متسطب على التليفزيون")));
            }
        }, "launch").start();
    }

    private static final java.util.concurrent.ExecutorService APP_INFO = java.util.concurrent.Executors.newSingleThreadExecutor();

    private Adb adbConnect(final String host) throws IOException {
        Adb.KeyStore ks = new Adb.KeyStore() {
            public String get(String k) { return prefs.getString(k, null); }

            public void put(String k, String v) { prefs.edit().putString(k, v).apply(); }
        };
        return Adb.connect(host, 5555, ks, Build.MODEL + "@tvremote", new Adb.Prompt() {
            public void waitingForApproval() {
                emit(obj("type", "adb", "state", "approve", "host", host));
            }
        });
    }

    /** تطبيقات النظام (الشاشة الرئيسية والإعدادات…) واللي موجودة أصلًا في القايمة مش بنحفظها. */
    static boolean worthLearning(String pkg) {
        if (pkg.isEmpty() || pkg.equals("android")) return false;
        if (pkg.equals("com.android.vending")) return true; // Google Play: ليها أيقونة في القايمة
        String[] skip = {"com.android.", "com.google.android.tvlauncher", "com.google.android.apps.tv.launcherx",
                "com.google.android.leanbacklauncher", "com.google.android.katniss", "com.google.android.gms",
                "com.google.android.tungsten", "com.google.android.backdrop", "com.google.android.tv.",
                "com.google.android.apps.tv.", "com.google.android.inputmethod", "com.google.android.leanback.ime",
                "com.mitv.", "com.xiaomi.",
                "com.droidlogic", "com.mediatek", "com.amlogic", "com.tvremote."};
        for (String k : skip) if (pkg.startsWith(k)) return false;
        return pkg.indexOf('.') > 0;
    }

    /** {الاسم، رابط الصورة} من Google Play، أو null. */
    static String[] playInfo(String pkg) {
        HttpURLConnection c = null;
        try {
            String hl = "en".equals(L.lang) ? "en" : "ar";
            c = (HttpURLConnection) new URL("https://play.google.com/store/apps/details?id="
                    + Uri.encode(pkg) + "&hl=" + hl).openConnection();
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36");
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            if (c.getResponseCode() != 200) {
                live_log("apps: no Play page for " + pkg + " (HTTP " + c.getResponseCode() + ")");
                return null;
            }
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0 && bo.size() < 3_000_000) bo.write(buf, 0, n);
            String html = bo.toString("UTF-8");
            String title = meta(html, "og:title");
            int dash = title.lastIndexOf(" - ");
            if (dash > 0) title = title.substring(0, dash);
            title = title.trim();
            String icon = meta(html, "og:image");
            if (icon.isEmpty()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                        "<img[^>]+src=\"(https://play-lh\\.googleusercontent\\.com/[^\"]+)\"[^>]*itemprop=\"image\"").matcher(html);
                if (m.find()) icon = m.group(1);
            }
            if (icon.startsWith("https://play-lh.googleusercontent.com/")) {
                int eq = icon.lastIndexOf('=');
                if (eq > icon.lastIndexOf('/')) icon = icon.substring(0, eq);
                icon += "=s128";
            }
            live_log("apps: " + pkg + " = " + title + (icon.isEmpty() ? " (no icon)" : ""));
            return new String[]{title, icon};
        } catch (Exception e) {
            live_log("apps: Play lookup failed for " + pkg + ": " + e);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void live_log(String s) {
        MainActivity a = live;
        if (a != null) a.onLgLog(s);
    }

    private static String meta(String html, String prop) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "<meta[^>]+property=\"" + prop + "\"[^>]+content=\"([^\"]*)\"").matcher(html);
        if (!m.find()) return "";
        return m.group(1).replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
                .replace("&lt;", "<").replace("&gt;", ">");
    }

    /** ⇄ في الويدجت: الجهاز اللي بعده. */
    private void nextDevice() {
        java.util.List<Dev> list = devList();
        if (list.size() < 2) return;
        int i = list.indexOf(active);
        Dev next = list.get((i + 1) % list.size());
        setActive(next);
        next.start("");
        kick();
    }

    /** بيطلّع اللينك (والعنوان) من «مشاركة»؛ بيرجع true لو فيه حاجة. */
    private boolean takeShareIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return false;
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null || text.trim().isEmpty()) return false;
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("https?://\\S+").matcher(text);
        String url = m.find() ? m.group() : text.trim();
        String title = subject != null && !subject.isEmpty() ? subject : text.replace(url, "").trim();
        try {
            pendingShare = new JSONObject().put("url", url).put("title", title).toString();
        } catch (Exception e) {
            return false;
        }
        onLgLog("share: " + url);
        intent.setAction(Intent.ACTION_MAIN); // عشان مايتبعتش تاني لو الشاشة اتلفّت
        return true;
    }

    /** يفتح Smart View بتاع سامسونج (أو إعدادات عرض الشاشة في أي موبايل تاني). */
    private void openMirror() {
        Intent[] tries = {
                getPackageManager().getLaunchIntentForPackage("com.samsung.android.smartmirroring"),
                new Intent("com.samsung.android.smartmirroring.CAPTURE"),
                new Intent("android.settings.CAST_SETTINGS"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS),
        };
        for (Intent i : tries) {
            if (i == null) continue;
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                onLgLog("mirror: opened " + (i.getComponent() != null ? i.getComponent() : i.getAction()));
                return;
            } catch (Exception e) {
                onLgLog("mirror: " + i.getAction() + " failed: " + e);
            }
        }
        emit(obj("type", "error", "msg", L.t("انزل بشريط الإشعارات ودوس Smart View")));
    }

    /** اللغة: من الإعدادات، والترجمة من نفس ملف الواجهة (assets/i18n.js). */
    private void loadLanguage() {
        L.lang = prefs.getString("lang", "ar");
        if (!L.EN.isEmpty()) return;
        try {
            InputStream in = getAssets().open("i18n.js");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            String js = out.toString("UTF-8");
            JSONObject o = new JSONObject(js.substring(js.indexOf('{'), js.lastIndexOf('}') + 1));
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                L.EN.put(k, o.getString(k));
            }
        } catch (Exception e) {
            onLgLog("i18n load failed: " + e);
        }
    }

    // ------------------------------------------------------------ JS → Java

    private class Bridge {
        @JavascriptInterface
        public String saved() {
            try {
                return prefs.getString("devices", "[]");
            } catch (Exception e) {
                return "[]";
            }
        }

        @JavascriptInterface
        public String lastHost() {
            return prefs.getString("last", "");
        }

        @JavascriptInterface
        public String appVersion() {
            return versionName() + " (" + versionCode() + ")";
        }

        @JavascriptInterface
        public void checkUpdate(boolean manual) {
            MainActivity.this.checkUpdate(manual);
        }

        @JavascriptInterface
        public void startUpdate() {
            MainActivity.this.startUpdate();
        }

        @JavascriptInterface
        public void setBars(final String hex, final boolean light) {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        int c = Color.parseColor(hex);
                        getWindow().setStatusBarColor(c);
                        getWindow().setNavigationBarColor(c);
                        web.setBackgroundColor(c);
                        View d = getWindow().getDecorView();
                        int f = d.getSystemUiVisibility();
                        int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                                | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
                        d.setSystemUiVisibility(light ? (f | lightFlags) : (f & ~lightFlags));
                    } catch (Exception ignored) { }
                }
            });
        }

        @JavascriptInterface
        public boolean isReady() {
            return ident != null;
        }

        @JavascriptInterface
        public void discover() {
            startDiscovery();
        }

        @JavascriptInterface
        public void connect(String h, String name, String k) {
            startConnect(h.trim(), name == null || name.isEmpty() ? h.trim() : name, k == null ? "" : k, true);
        }

        /** يضيف جهاز للتابات ويوصل بيه في الخلفية من غير ما يفتح تابه. */
        @JavascriptInterface
        public void addTab(String h, String name, String k) {
            startConnect(h.trim(), name == null || name.isEmpty() ? h.trim() : name, k == null ? "" : k, false);
        }

        /** يفتح تاب جهاز موجود. */
        @JavascriptInterface
        public void activate(String h) {
            Dev d;
            synchronized (devs) { d = devs.get(h); }
            if (d != null) setActive(d);
        }

        /** يشيل جهاز من التابات ويقفل الاتصال بيه. */
        @JavascriptInterface
        public void removeDevice(String h) {
            Dev d;
            synchronized (devs) { d = devs.remove(h); }
            if (d == null) return;
            d.stop();
            saveTabs();
            if (active == d) {
                Dev next;
                synchronized (devs) { next = devs.isEmpty() ? null : devs.values().iterator().next(); }
                if (next != null) setActive(next);
                else clearActive();
            }
            emitTabs();
        }

        /** مداخل تليفزيون LG معيّن (حتى لو مش هو التاب المفتوح). */
        @JavascriptInterface
        public String inputsOf(String h) {
            Dev d;
            synchronized (devs) { d = devs.get(h); }
            JSONArray in = d == null ? null : d.inputs;
            return in == null ? "[]" : in.toString();
        }

        /**
         * يقلب تليفزيون LG (من أي تاب) على مدخل معيّن. الجهاز اللي على المدخل ده (زي Mi Box)
         * بيصحى من HDMI-CEC، فبنخلي كل الأجهزة تحاول توصل كل ثانية لحد ما يصحى.
         */
        @JavascriptInterface
        public boolean switchInputOn(String lgHost, final String inputId) {
            Dev d;
            synchronized (devs) { d = devs.get(lgHost); }
            final Remote c = d == null ? null : d.client;
            if (!(c instanceof LgClient) || !c.isConnected()) return false;
            wakeUntil = System.currentTimeMillis() + 90000;
            kick();
            onLgLog("switch " + lgHost + " to " + inputId);
            sender.execute(new Runnable() {
                public void run() {
                    try {
                        ((LgClient) c).switchInput(inputId);
                    } catch (IOException e) {
                        emit(obj("type", "error", "msg", L.t("معرفناش نقلب التليفزيون: ") + msg(e)));
                    }
                }
            });
            return true;
        }

        /** الصوت لرقم: LG بيتظبط على طول، والباقي بندوس علّي/وطّي لحد الرقم. */
        @JavascriptInterface
        public void setVolume(final int level) {
            final Dev d = active;
            if (d == null) return;
            final Remote c = d.client;
            if (c == null || !c.isConnected()) {
                emit(obj("type", "notConnected"));
                return;
            }
            lastUse = System.currentTimeMillis();
            // الصوت بيتظبط على الـ worker مش الـ sender: التكرار (لحد 40 ضغطة × 70ms)
            // كان بيوقف باقي الأزرار لحد ~2.8 ثانية. الـ epoch بيلغي خطوة قديمة
            // لو جه طلب صوت أجدد.
            final int epoch = ++volumeEpoch;
            worker.execute(new Runnable() {
                public void run() {
                    try {
                        if (c instanceof LgClient) {
                            ((LgClient) c).setVolume(level);
                            return;
                        }
                        if (c instanceof SamsungClient) {
                            ((SamsungClient) c).setVolume(level);
                            return;
                        }
                        if (d.volume < 0) return; // مش عارفين الصوت الحالي
                        int diff = level - d.volume;
                        int code = diff > 0 ? 24 : 25;
                        for (int i = 0; i < Math.min(Math.abs(diff), 40); i++) {
                            if (epoch != volumeEpoch) return; // طلب صوت أجدد لغى ده
                            c.sendKey(code, TvClient.SHORT);
                            sleep(70);
                        }
                    } catch (IOException e) {
                        emit(obj("type", "error", "msg", msg(e)));
                    }
                }
            });
        }

        /** «صوت»: تقول الكلام والموبايل يحوّله لنص يتبعت للتليفزيون. */
        @JavascriptInterface
        public void voice() {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                        i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                        i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "en".equals(L.lang) ? "en-US" : "ar-SA");
                        i.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, L.t("قول اللي عايز تكتبه على التليفزيون"));
                        startActivityForResult(i, REQ_VOICE);
                    } catch (Exception e) {
                        onLgLog("voice: " + e);
                        emit(obj("type", "error", "msg", L.t("الكتابة بالصوت مش متاحة")));
                    }
                }
            });
        }

        /** اللينك اللي جه من «مشاركة» (مرة واحدة). */
        @JavascriptInterface
        public String takeShare() {
            String s = pendingShare;
            pendingShare = null;
            return s == null ? "" : s;
        }

        /** يبعت لينك لجهاز معيّن في التابات (LG أو Android TV). */
        @JavascriptInterface
        public boolean castTo(String h, final String url) {
            Dev d;
            synchronized (devs) { d = devs.get(h); }
            final Remote c = d == null ? null : d.client;
            if (c == null || !c.isConnected() || c instanceof GmsClient) return false;
            onLgLog("cast to " + h + ": " + url);
            final String name = d.name;
            sender.execute(new Runnable() {
                public void run() {
                    try {
                        c.launch(url);
                        emit(obj("type", "casted", "name", name));
                    } catch (IOException e) {
                        emit(obj("type", "error", "msg", L.t("معرفناش نبعت اللينك: ") + msg(e)));
                    }
                }
            });
            return true;
        }

        @JavascriptInterface
        public void openMirror() {
            runOnUiThread(new Runnable() { public void run() { MainActivity.this.openMirror(); } });
        }

        @JavascriptInterface
        public void setLang(String l) {
            String v = "en".equals(l) ? "en" : "ar";
            prefs.edit().putString("lang", v).apply();
            L.lang = v;
            RemoteService.refresh(MainActivity.this);
        }

        @JavascriptInterface
        public String tabs() {
            return prefs.getString("tabs", "[]");
        }

        /** القديمة: تقفل الجهاز المفتوح وتشيله من التابات. */
        @JavascriptInterface
        public void disconnect() {
            Dev d = active;
            if (d != null) removeDevice(d.host);
        }

        @JavascriptInterface
        public void forget(String h) {
            try {
                JSONArray arr = new JSONArray(prefs.getString("devices", "[]"));
                JSONArray out = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    if (!h.equals(arr.getJSONObject(i).optString("host"))) out.put(arr.getJSONObject(i));
                }
                prefs.edit().putString("devices", out.toString()).apply();
                if (h.equals(prefs.getString("last", ""))) prefs.edit().remove("last").apply();
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void pairStart(final String h, String name) {
            if (h == null || h.isEmpty()) return;
            onLgLog("pair: start " + h + (ident == null ? " (no phone key yet)" : ""));
            if (ident == null) {
                // مفتاح الموبايل لسه متجهزش (أو فشل): نقول بدل ما الشاشة تفضل مستنية
                emit(obj("type", "pairError", "msg", L.t("مفتاح الأمان بتاع الموبايل لسه متجهزش، اقفل التطبيق وافتحه تاني")));
                return;
            }
            final Dev d = devFor(h, name == null || name.isEmpty() ? h : name);
            if (d == null) return;
            d.stop(); // وقف محاولات الاتصال لحد ما الاقتران يخلص
            d.kind = "atv";
            final TvClient c = d.newTvClient();
            pairing = d;
            pairingClient = c; // الاقتران بيكمل بنفس الـ client ده
            setActive(d);
            worker.execute(new Runnable() {
                public void run() {
                    try {
                        c.startPairing(h);
                        onLgLog("pair: TV is showing the code");
                        emit(obj("type", "pairCode"));
                    } catch (IOException | RuntimeException e) {
                        onLgLog("pair: start failed: " + e);
                        emit(obj("type", "pairError", "msg", L.t("معرفناش نبدأ الاقتران: ") + msg(e)));
                    }
                }
            });
        }

        @JavascriptInterface
        public void pairFinish(final String code) {
            final Dev d = pairing;
            final TvClient c = pairingClient; // نفس الـ client اللي عمله pairStart
            if (d == null || c == null) return;
            worker.execute(new Runnable() {
                public void run() {
                    try {
                        c.finishPairing(code);
                        emit(obj("type", "paired"));
                        pairingClient = null;
                        if (pairing == d) pairing = null;
                        d.start("atv");
                    } catch (TvClient.WrongCodeException e) {
                        emit(obj("type", "pairError", "msg", e.getMessage(), "retry", "1"));
                    } catch (IOException e) {
                        emit(obj("type", "pairError", "msg", L.t("الاقتران فشل: ") + msg(e)));
                    } catch (RuntimeException e) {
                        // غلطة غير متوقعة كانت بتقتل الـ worker من غير ما المستخدم يعرف
                        emit(obj("type", "pairError", "msg", L.t("الاقتران فشل: ") + msg(e)));
                    }
                }
            });
        }

        @JavascriptInterface
        public void pairCancel() {
            final Dev d = pairing;
            final TvClient c = pairingClient; // نفس الـ client اللي عمله pairStart
            pairing = null;
            if (c != null) worker.execute(new Runnable() { public void run() { c.cancelPairing(); } });
        }

        @JavascriptInterface
        public void key(final int code) {
            keyDir(code, TvClient.SHORT);
        }

        @JavascriptInterface
        public void keyDir(final int code, final int dir) {
            keyDirect(code, dir);
        }

        @JavascriptInterface
        public boolean getNotif() {
            return prefs.getBoolean("notif", true);
        }

        @JavascriptInterface
        public void setNotif(boolean on) {
            prefs.edit().putBoolean("notif", on).apply();
            if (on) askNotifPermission(true);
        }

        /** الماوس في تليفزيونات LG. */
        @JavascriptInterface
        public void pointer(final int dx, final int dy) {
            send(new IoTask() { public void run(Remote c) throws IOException { if (c instanceof LgClient) ((LgClient) c).move(dx, dy); } });
        }

        /** LG: id زي HDMI_1. */
        @JavascriptInterface
        public void switchInput(final String id) {
            send(new IoTask() { public void run(Remote c) throws IOException { if (c instanceof LgClient) ((LgClient) c).switchInput(id); } });
        }

        @JavascriptInterface
        public void click() {
            send(new IoTask() { public void run(Remote c) throws IOException { if (c instanceof LgClient) ((LgClient) c).click(); } });
        }

        @JavascriptInterface
        public void scroll(final int dx, final int dy) {
            send(new IoTask() { public void run(Remote c) throws IOException { if (c instanceof LgClient) ((LgClient) c).scroll(dx, dy); } });
        }

        @JavascriptInterface
        public String getMac() {
            String h = host;
            return h == null ? "" : prefs.getString("lgmac:" + h, "");
        }

        /** MAC مكتوب بالإيد (من إعدادات الشبكة في التليفزيون). */
        @JavascriptInterface
        public boolean setMac(String macs) {
            String h = host;
            if (h == null) return false;
            StringBuilder sb = new StringBuilder();
            for (String m : macs.split("[,\\s]+")) {
                m = m.trim().replace('-', ':').toLowerCase(java.util.Locale.US);
                if (m.isEmpty()) continue;
                if (!m.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}")) return false;
                if (sb.length() > 0) sb.append(',');
                sb.append(m);
            }
            prefs.edit().putString("lgmac:" + h, sb.toString()).apply();
            onLgLog("MAC set by user: " + sb);
            return true;
        }

        @JavascriptInterface
        public String diagnostics() {
            StringBuilder sb = new StringBuilder();
            sb.append("app ").append(versionName()).append(" • ").append(kind).append(" • ").append(host).append('\n');
            String crash = prefs.getString("lastCrash", "");
            if (!crash.isEmpty()) sb.append("LAST CRASH: ").append(crash).append('\n');
            for (Dev d : devList()) sb.append("tab: ").append(d.kind).append(' ').append(d.host).append(' ').append(d.state).append(d == active ? " (active)" : "").append('\n');
            if (wakesByWifi(kind) && host != null) sb.append("saved MAC: ").append(prefs.getString("lgmac:" + host, "none")).append('\n');
            synchronized (diag) {
                for (String l : diag) sb.append(l).append('\n');
            }
            return sb.toString();
        }

        @JavascriptInterface
        public void share(String text) {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            try { startActivity(Intent.createChooser(i, L.t("ابعت السجل"))); } catch (Exception ignored) { }
        }

        /** زرار ريسيفر بالكود بتاعه مباشرة (FAV، TV/Radio...). */
        @JavascriptInterface
        public void rawKey(final int stbKey) {
            send(new IoTask() { public void run(Remote c) throws IOException { if (c instanceof GmsClient) ((GmsClient) c).sendRaw(stbKey); } });
        }

        @JavascriptInterface
        public String kind() {
            return kind;
        }

        @JavascriptInterface
        public void text(final String t) {
            send(new IoTask() { public void run(Remote c) throws IOException { c.sendText(t); } });
        }

        @JavascriptInterface
        public void launch(final String link) {
            final Dev d = active;
            final Remote r = remote;
            String pre = "market://launch?id=";
            if (d != null && r instanceof TvClient && r.isConnected() && link != null && link.startsWith(pre)) {
                launchPackage(d, (TvClient) r, link.substring(pre.length()).trim());
                return;
            }
            send(new IoTask() { public void run(Remote c) throws IOException { c.launch(link); } });
        }

        /** يجيب كل التطبيقات المتسطبة على Android TV عن طريق ADB (لازم USB debugging يبقى شغال). */
        @JavascriptInterface
        public void adbScan() {
            final Dev d = active;
            if (d == null || !"atv".equals(d.kind)) return;
            d.adbScan();
        }

        @JavascriptInterface
        public void vibrate(int ms) {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && prefs.getBoolean("vibrate", true)) {
                    if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
                    else v.vibrate(ms);
                }
            } catch (Exception ignored) { }
        }

        /** ألوان الثيم عشان الويدجت يبقى بنفس شكل التطبيق. */
        @JavascriptInterface
        public void setWidgetTheme(String bg, String panel, String accent, boolean light) {
            RemoteWidget.setTheme(MainActivity.this, bg, panel, accent, light);
        }

        @JavascriptInterface
        public void setVibrate(boolean on) {
            prefs.edit().putBoolean("vibrate", on).apply();
        }

        @JavascriptInterface
        public boolean getVibrate() {
            return prefs.getBoolean("vibrate", true);
        }

        @JavascriptInterface
        public void resetIdentity() {
            ClientIdentity.reset();
            worker.execute(new Runnable() {
                public void run() {
                    try {
                        ident = ClientIdentity.load();
                        phoneName = nameFor(ident);
                        // أجهزة Android TV محتاجة اقتران من جديد بالمفتاح الجديد
                        for (Dev d : devList()) if ("atv".equals(d.kind)) { d.stop(); d.client = null; d.start("atv"); }
                    } catch (Exception ignored) { }
                }
            });
        }
    }

    void keyDirect(final int code, final int dir) {
        Remote r = remote;
        if (code == 26 && wakesByWifi(kind) && (r == null || !r.isConnected())) {
            wakeLg(); // LG أو سامسونج مقفول: نشغله بالواي فاي (Wake-on-LAN)
            return;
        }
        final long queued = System.currentTimeMillis();
        final boolean repeatable = dir == TvClient.SHORT && isRepeatKey(code);
        if (repeatable && pendingRepeats.get() >= 3) return; // الاتصال واقف: منكوّمش ضغطات
        if (repeatable) pendingRepeats.incrementAndGet();
        send(new IoTask() {
            public void run(Remote c) throws IOException {
                if (repeatable) pendingRepeats.decrementAndGet();
                // ضغطة الصوت/القناة اللي استنت أكتر من 800ms (الاتصال كان واقف) نرميها
                // بدل ما تتنفذ مع غيرها مرة واحدة والصوت ينط
                if (repeatable && System.currentTimeMillis() - queued > 800) return;
                c.sendKey(code, dir);
            }
        }, repeatable ? pendingRepeats : null);
    }

    /** ضغطات الصوت والقنوات والأسهم — اللي بتتكرر وانت ضاغط مطوّل. */
    private static boolean isRepeatKey(int code) {
        return code == 24 || code == 25 || code == 166 || code == 167
                || (code >= 19 && code <= 22);
    }

    private final java.util.concurrent.atomic.AtomicInteger pendingRepeats = new java.util.concurrent.atomic.AtomicInteger();

    /** زرار من الإشعار. */
    void external(final int code) {
        lastUse = System.currentTimeMillis();
        runOnUiThread(new Runnable() { public void run() { keyDirect(code, TvClient.SHORT); } });
    }

    /** زرار ✕ في الإشعار أو عدّت ساعة من غير استخدام: نقفل الاتصال لحد ما تفتح التطبيق. */
    void externalClose(String why) {
        onLgLog("notification closed (" + why + ")");
        if (resumed) return;
        for (Dev d : devList()) {
            final Remote c = d.client;
            if (c != null) worker.execute(new Runnable() { public void run() { c.disconnect(); } });
        }
    }

    /** الإشعار محتاج إذن في أندرويد 13+. */
    private void askNotifPermission(boolean force) {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        if (!force && prefs.getBoolean("notifAsked", false)) return;
        prefs.edit().putBoolean("notifAsked", true).apply();
        final Activity a = this;
        runOnUiThread(new Runnable() {
            public void run() {
                try { a.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7); } catch (Exception ignored) { }
            }
        });
    }

    private boolean notifAllowed() {
        if (!prefs.getBoolean("notif", true)) return false;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    private interface IoTask {
        void run(Remote c) throws IOException;
    }

    private void send(final IoTask task) {
        send(task, null);
    }

    /** counter (لو مش null) اتزوّد قبل النداء، وبينقص هنا لو المهمة متبعتتش. */
    private void send(final IoTask task, java.util.concurrent.atomic.AtomicInteger counter) {
        lastUse = System.currentTimeMillis();
        final Remote c = remote;
        if (c == null || !c.isConnected()) {
            if (counter != null) counter.decrementAndGet();
            emit(obj("type", "notConnected"));
            return;
        }
        sender.execute(new Runnable() {
            public void run() {
                try {
                    task.run(c);
                } catch (TvClient.UserNotice e) {
                    emit(obj("type", "error", "msg", e.getMessage())); // مش عطل: الاتصال يفضل زي ما هو
                } catch (IOException e) {
                    if (c instanceof LgClient || c instanceof SamsungClient) {
                        // في LG وسامسونج الاتصال الأساسي سليم؛ بس نقول للمستخدم إيه اللي حصل
                        onLgLog("key failed: " + e);
                        emit(obj("type", "error", "msg", msg(e)));
                    } else {
                        c.disconnect(); // الـ loop هيعيد الاتصال
                    }
                }
            }
        });
    }

    // ------------------------------------------------------- Devices (tabs)

    private java.util.List<Dev> devList() {
        synchronized (devs) {
            return new java.util.ArrayList<>(devs.values());
        }
    }

    /** الجهاز ده لو موجود، أو جهاز جديد في التابات (null لو التابات مليانة). */
    private Dev devFor(String h, String name) {
        synchronized (devs) {
            Dev d = devs.get(h);
            if (d != null) {
                d.name = name;
                return d;
            }
            if (devs.size() >= MAX_TABS) return null;
            d = new Dev(h, name);
            devs.put(h, d);
        }
        saveTabs();
        return devs.get(h);
    }

    private void startConnect(final String h, final String name, final String wantKind, boolean activate) {
        Dev d = devFor(h, name);
        if (d == null) {
            emit(obj("type", "error", "msg", L.t("التابات مليانة (") + MAX_TABS + L.t(" أجهزة) — شيل جهاز بضغطة طويلة على تابه")));
            emit(obj("type", "tabsFull"));
            return;
        }
        if (activate) setActive(d);
        d.start(wantKind);
        emitTabs();
    }

    private void setActive(Dev d) {
        active = d;
        host = d.host;
        hostName = d.name;
        kind = d.kind;
        remote = d.client;
        nName = d.name;
        nState = d.state;
        nVolume = d.volume;
        nMuted = d.muted;
        prefs.edit().putString("last", d.host).apply();
        d.replay(); // ابعت للواجهة كل حالة الجهاز ده
        emitTabs();
        RemoteService.refresh(this);
    }

    private void clearActive() {
        active = null;
        host = null;
        hostName = "";
        kind = "";
        remote = null;
        nState = "offline";
        nVolume = -1;
        RemoteService.refresh(this);
    }

    private void saveTabs() {
        try {
            JSONArray arr = new JSONArray();
            for (Dev d : devList()) arr.put(new JSONObject().put("host", d.host).put("name", d.name).put("kind", d.kind));
            prefs.edit().putString("tabs", arr.toString()).apply();
        } catch (Exception ignored) { }
    }

    private void emitTabs() {
        try {
            JSONArray arr = new JSONArray();
            Dev a = active;
            for (Dev d : devList()) {
                arr.put(new JSONObject().put("host", d.host).put("name", d.name).put("kind", d.kind)
                        .put("state", d.state).put("volume", d.volume).put("active", d == a));
            }
            emit(new JSONObject().put("type", "tabs").put("list", arr));
        } catch (Exception ignored) { }
    }

    /**
     * جهاز واحد في التابات: اتصاله، والـ loop اللي بيعيد الاتصال، وآخر حالة (صوت، تطبيق، مصادر...).
     * كل جهاز ليه اتصاله المستقل، فالتنقل بين التابات بيبقى فوري.
     */
    final class Dev implements TvClient.Listener, LgClient.Events, GmsClient.Events {
        final String host;
        volatile String name;
        volatile String kind = "";
        volatile Remote client;
        volatile String state = "connecting";
        volatile int volume = -1;
        volatile int volMax;
        volatile boolean muted;
        volatile String app = "";
        volatile Boolean power;
        volatile JSONArray apps;
        volatile JSONArray inputs;
        volatile String chNum = "";
        volatile String chName = "";
        volatile String vendor = "";
        volatile String model = "";
        private volatile boolean looping;
        private volatile boolean stopped;
        private volatile String wantKind = "";

        Dev(String host, String name) {
            this.host = host;
            this.name = name;
        }

        boolean isActive() {
            return active == this;
        }

        TvClient newTvClient() {
            TvClient c = new TvClient(ident.keyManagers, ident.cert, phoneName, this);
            client = c;
            if (isActive()) remote = c;
            return c;
        }

        void start(String want) {
            if (want != null && !want.isEmpty()) wantKind = want;
            stopped = false;
            if (looping) {
                kick(); // شغال: خليه يحاول دلوقتي
                return;
            }
            looping = true;
            worker.execute(new Runnable() {
                public void run() {
                    try {
                        // loop بيرجع true لما النوع اللي بنجربه طلع غلط: نفحص من الأول
                        while (!stopped && loop()) { }
                    } finally {
                        looping = false;
                    }
                }
            });
        }

        void stop() {
            stopped = true;
            kick();
            final Remote c = client;
            if (c != null) worker.execute(new Runnable() { public void run() { c.disconnect(); } });
        }

        private void setState(String st, String msg) {
            state = st;
            if (isActive()) {
                nState = st;
                if (!"connected".equals(st)) nVolume = -1;
                RemoteService.refresh(MainActivity.this);
            }
            emit(obj("type", "status", "state", st, "host", host, "name", name, "vendor", vendor, "model", model, "kind", kind, "msg", msg));
            emitTabs();
        }

        private void log(String line) {
            String n = name.length() > 14 ? name.substring(0, 14) : name;
            // لازم MainActivity.this: الـ onLgLog اللي جوه Dev بينادي log() تاني (كان بيعمل loop ويقفل التطبيق)
            MainActivity.this.onLgLog("[" + n + "] " + line);
        }

        private boolean loop() {
            // لو مش عارفين نوع التليفزيون (IP مكتوب بالإيد) بنشوف البورتات المفتوحة
            String k = wantKind;
            if (k.isEmpty()) k = kind;
            String savedK = savedKind(host);
            if (k.isEmpty()) k = savedK;
            // النوع جاي من الحفظ (مش من المستخدم ولا من الفحص): لو فضل يفشل بنمسحه
            // عشان الاتصال الجاي يفحص من الأول بدل ما يثق فيه على طول.
            boolean savedKindUsed = !savedK.isEmpty() && savedK.equals(k);
            boolean probeFailed = false;
            if (k.isEmpty()) {
                setState("connecting", "");
                k = probe(host);
                probeFailed = k.isEmpty();
                log("probe " + host + ": " + (k.isEmpty() ? "no TV/receiver ports open (6466, 3000/3001, 8001, 20000)" : k));
            }
            if (stopped) return false;
            if (k.isEmpty()) {
                setState("offline", L.t("مش لاقي تليفزيون على ") + host);
                k = "atv";
            }
            Remote c = client;
            boolean sameKind = k.equals(kind);
            kind = k;
            if (c == null || !sameKind) {
                if ("lg".equals(k)) {
                    c = new LgClient(prefs.getString("lgkey:" + host, null), this, this);
                } else if ("rcv".equals(k)) {
                    c = new GmsClient(this, this);
                } else if ("sam".equals(k)) {
                    c = new SamsungClient(prefs.getString("lgkey:" + host, null), phoneName.isEmpty() ? "TV Remote" : phoneName, this, this);
                } else {
                    while (ident == null && !stopped) pause(500); // مستنيين مفتاح الأمان
                    if (stopped) return false;
                    c = new TvClient(ident.keyManagers, ident.cert, phoneName, this);
                }
                client = c;
            }
            // الفحص فشل (مفيش بورتات مفتوحة): منحفظش النوع الافتراضي "atv"
            // — لا في الأجهزة المحفوظة ولا في التابات — عشان منثبّتش نوع غلط.
            if (!probeFailed) {
                remember(host, name, k);
                saveTabs();
            }
            if (isActive()) {
                kind = k;
                MainActivity.this.kind = k;
                remote = c;
                nName = name;
                emit(obj("type", "kind", "kind", k, "host", host));
            }
            int fails = 0;
            while (!stopped) {
                if (!resumed && !RemoteService.running && !widgetAwake()) { pause(30000); continue; }
                setState("connecting", "");
                long t0 = System.currentTimeMillis();
                try {
                    c.runRemote(host);
                } catch (TvClient.NeedsPairingException e) {
                    log("needs pairing: " + e.getCause());
                    if (!stopped) {
                        setState("pair", "");
                        emit(obj("type", "needPair", "host", host, "name", name));
                    }
                    return false;
                } catch (LgClient.RejectedException e) {
                    if (!stopped) {
                        setState("rejected", e.getMessage());
                        emit(obj("type", "lgRejected", "msg", e.getMessage(), "host", host));
                    }
                    return false;
                } catch (IOException e) {
                    if (stopped) return false;
                    if (System.currentTimeMillis() - t0 > 20000) fails = 0;
                    if (!resumed && !RemoteService.running && !widgetAwake()) fails = 0; // اتقفل عشان خرجنا من التطبيق، مش عطل
                    else fails++;
                    if ((savedKindUsed || probeFailed) && fails >= 2) {
                        // النوع ده كان تخمين (محفوظ من قبل، أو "atv" لأن الفحص فشل) وفشل
                        // مرتين ورا بعض: نمسحه ونفحص البورتات من الأول — مثلًا LG كان مقفول
                        // أول مرة واتفتح دلوقتي.
                        if (savedKindUsed) clearSavedKind(host);
                        kind = "";
                        wantKind = "";
                        setState("offline", msg(e));
                        pause(probeFailed ? 3000 : 700);
                        return !stopped;
                    }
                    setState("offline", msg(e));
                }
                if (System.currentTimeMillis() < wakeUntil) {
                    fails = 0;
                    pause(1000); // بعد أمر التشغيل: بنحاول كل ثانية لحد ما واي فاي التليفزيون يرجع
                } else {
                    pause(Math.min(8000, 700L * fails));
                }
            }
            return false;
        }

        /** لما تابه يتفتح: ابعت للواجهة كل حالته. */
        void replay() {
            if ("atv".equals(kind)) loadSeen();
            emit(obj("type", "kind", "kind", kind, "host", host));
            emit(obj("type", "status", "state", state, "host", host, "name", name, "vendor", vendor, "model", model, "kind", kind));
            if (volume >= 0) emit(obj("type", "volume", "level", String.valueOf(volume), "max", String.valueOf(volMax), "muted", muted ? "1" : "", "host", host));
            emit(obj("type", "app", "pkg", app, "host", host));
            if (power != null) emit(obj("type", "power", "on", power ? "1" : "", "host", host));
            try {
                emit(new JSONObject().put("type", "apps").put("list", apps == null ? new JSONArray() : apps).put("host", host));
                emit(new JSONObject().put("type", "inputs").put("list", inputs == null ? new JSONArray() : inputs).put("host", host));
            } catch (Exception ignored) { }
            if (!chNum.isEmpty()) emit(obj("type", "channel", "num", chNum, "name", chName, "host", host));
            // لو الاقتران شغال دلوقتي على الجهاز ده منبعتش needPair تاني — كانت بتفتح
            // الاقتران من الأول وتبوّظ الكود اللي ظاهر على التليفزيون (لوب)
            if ("pair".equals(state) && pairing != this) emit(obj("type", "needPair", "host", host, "name", name));
        }

        // ---- TvClient.Listener
        @Override
        public void onConnected(String vendor, String model) {
            this.vendor = vendor;
            this.model = model;
            setState("connected", "");
            if (isActive()) {
                nName = name;
                askNotifPermission(false); // أول مرة بس
                flushWidgetKey("lg".equals(kind));
            }
        }

        @Override
        public void onDisconnected(String reason) {
            volume = -1;
            setState("offline", reason);
        }

        @Override
        public void onPower(boolean on) {
            power = on;
            emit(obj("type", "power", "on", on ? "1" : "", "host", host));
        }

        @Override
        public void onVolume(int level, int max, boolean m) {
            boolean changed = level != volume || m != muted;
            volume = level;
            volMax = max;
            muted = m;
            emit(obj("type", "volume", "level", String.valueOf(level), "max", String.valueOf(max), "muted", m ? "1" : "", "host", host));
            if (changed && isActive()) {
                nVolume = level;
                nMuted = m;
                RemoteService.refresh(MainActivity.this);
            }
        }

        @Override
        public void onApp(String pkg) {
            app = pkg;
            emit(obj("type", "app", "pkg", pkg, "host", host));
            learnApp(pkg);
        }

        // ---- التطبيقات اللي اتعلمناها (Android TV)
        // البروتوكول مش بيدّي قايمة التطبيقات، بس التليفزيون بيقول كل تطبيق بيتفتح
        // (حتى من الريموت الأصلي). فبنحفظ كل تطبيق اتفتح، واسمه وصورته من Google Play.
        private boolean seenLoaded;

        private synchronized void loadSeen() {
            if (seenLoaded) return;
            seenLoaded = true;
            JSONArray a;
            try {
                a = new JSONArray(prefs.getString("seen:" + host, "[]"));
            } catch (Exception e) {
                a = new JSONArray();
            }
            apps = a;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && o.optString("icon").isEmpty()) fetchAppInfo(o.optString("id"));
            }
        }

        private void saveSeen(JSONArray a) {
            apps = a;
            prefs.edit().putString("seen:" + host, a.toString()).apply();
            try {
                emit(new JSONObject().put("type", "apps").put("list", a).put("host", host));
            } catch (Exception ignored) { }
        }

        private void learnApp(String pkg) {
            if (!"atv".equals(kind) || pkg == null || !worthLearning(pkg)) return;
            loadSeen();
            synchronized (this) {
                JSONArray old = apps == null ? new JSONArray() : apps;
                JSONArray a = new JSONArray();
                JSONObject me = null;
                for (int i = 0; i < old.length(); i++) {
                    JSONObject o = old.optJSONObject(i);
                    if (o == null) continue;
                    if (pkg.equals(o.optString("id"))) me = o;
                    else a.put(o);
                }
                if (me != null && old.length() > 0 && old.optJSONObject(0) == me) return; // أول واحد أصلًا
                boolean fresh = me == null;
                if (fresh) me = obj("id", pkg, "title", "", "icon", "");
                // الأحدث الأول، وبحد أقصى 40
                JSONArray out = new JSONArray().put(me);
                for (int i = 0; i < a.length() && out.length() < 40; i++) out.put(a.opt(i));
                saveSeen(out);
                if (fresh) {
                    onLgLog("apps: learned " + pkg);
                    fetchAppInfo(pkg);
                }
            }
        }

        /** الاسم والصورة من صفحة التطبيق على Google Play (من الموبايل). */
        private void fetchAppInfo(final String pkg) {
            APP_INFO.execute(new Runnable() {
                public void run() {
                    String[] info = playInfo(pkg);
                    if (info == null) return;
                    synchronized (Dev.this) {
                        JSONArray a = apps;
                        if (a == null) return;
                        for (int i = 0; i < a.length(); i++) {
                            JSONObject o = a.optJSONObject(i);
                            if (o == null || !pkg.equals(o.optString("id"))) continue;
                            try {
                                if (!info[0].isEmpty()) o.put("title", info[0]);
                                if (!info[1].isEmpty()) o.put("icon", info[1]);
                            } catch (Exception ignored) { }
                            saveSeen(a);
                            return;
                        }
                    }
                }
            });
        }

        /** كل التطبيقات اللي ليها أيقونة على التليفزيون، عن طريق ADB. */
        void adbScan() {
            new Thread(new Runnable() {
                public void run() {
                    emit(obj("type", "adb", "state", "connecting", "host", host));
                    Adb a = null;
                    try {
                        a = adbConnect(host);
                        java.util.Set<String> pkgs = a.launchableApps();
                        prefs.edit().putBoolean("adbOk:" + host, true).apply();
                        onLgLog("adb: " + pkgs.size() + " apps: " + pkgs);
                        loadSeen();
                        int added = 0;
                        synchronized (Dev.this) {
                            JSONArray list = apps == null ? new JSONArray() : apps;
                            java.util.Set<String> have = new java.util.HashSet<>();
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject o = list.optJSONObject(i);
                                if (o == null) continue;
                                have.add(o.optString("id"));
                                // "adb" = متسطب فعلًا (الواجهة بتخبّي الأساسيين اللي مش متسطبين)
                                if (pkgs.contains(o.optString("id"))) try { o.put("src", "adb"); } catch (Exception ignored) { }
                            }
                            java.util.List<String> fresh = new java.util.ArrayList<>();
                            for (String p : pkgs) {
                                if (!worthLearning(p) || have.contains(p)) continue;
                                list.put(obj("id", p, "title", "", "icon", "", "src", "adb"));
                                fresh.add(p);
                            }
                            added = fresh.size();
                            saveSeen(list);
                            for (String p : fresh) fetchAppInfo(p);
                        }
                        emit(obj("type", "adb", "state", "done", "count", String.valueOf(added), "host", host));
                    } catch (Adb.AdbException e) {
                        onLgLog("adb: " + e.reason + " " + e.getMessage());
                        emit(obj("type", "adb", "state", "error", "reason", e.reason, "host", host));
                    } catch (IOException e) {
                        onLgLog("adb: " + e);
                        emit(obj("type", "adb", "state", "error", "reason", "proto", "host", host));
                    } finally {
                        if (a != null) a.close();
                    }
                }
            }, "adb").start();
        }

        // ---- LgClient.Events
        @Override
        public void onLgPrompt() {
            emit(obj("type", "lgPrompt", "host", host, "name", name));
        }

        @Override
        public void onLgKey(String clientKey) {
            prefs.edit().putString("lgkey:" + host, clientKey).apply();
            emit(obj("type", "paired", "host", host));
        }

        @Override
        public void onLgMac(String mac) {
            // لو المستخدم كاتب MAC بإيده بنضيفه للي التليفزيون اداهولنا
            String old = prefs.getString("lgmac:" + host, "");
            java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
            for (String m : (mac + "," + old).split(",")) if (!m.trim().isEmpty()) all.add(m.trim().toLowerCase(java.util.Locale.US));
            StringBuilder sb = new StringBuilder();
            for (String m : all) { if (sb.length() > 0) sb.append(','); sb.append(m); }
            prefs.edit().putString("lgmac:" + host, sb.toString()).apply();
        }

        @Override
        public void onLgLog(String line) {
            log(line);
        }

        @Override
        public void onRcvLog(String line) {
            log(line);
        }

        @Override
        public void onLgUnsigned() {
            prefs.edit().putBoolean("lgUnsigned", true).apply();
        }

        @Override
        public void onLgChannel(String number, String name) {
            chNum = number;
            chName = name;
            emit(obj("type", "channel", "num", number, "name", name, "host", host));
        }

        @Override
        public void onLgInputs(JSONArray list) {
            inputs = list;
            try {
                emit(new JSONObject().put("type", "inputs").put("list", list).put("host", host));
            } catch (Exception ignored) { }
        }

        @Override
        public void onLgApps(JSONArray list) {
            apps = list;
            try {
                emit(new JSONObject().put("type", "apps").put("list", list).put("host", host));
            } catch (Exception ignored) { }
        }
    }

    private final Object loopLock = new Object();

    /** انتظار بين محاولات الاتصال، وبيخلص بدري لو رجعنا للتطبيق أو دسنا تشغيل. */
    private void pause(long ms) {
        if (ms <= 0) return;
        synchronized (loopLock) {
            try { loopLock.wait(ms); } catch (InterruptedException ignored) { }
        }
    }

    private void kick() {
        synchronized (loopLock) {
            loopLock.notifyAll();
        }
    }

    /** بيشوف التليفزيون نوعه إيه من البورتات: 6466 = Android TV، 3000/3001 = LG. */
    private static String probe(String h) {
        if (portOpen(h, TvClient.REMOTE_PORT, 1500)) return "atv";
        if (portOpen(h, LgClient.portWss, 1500) || portOpen(h, LgClient.portWs, 1500)) return "lg";
        if (portOpen(h, SamsungClient.PORT_WS, 1500) && SamsungClient.info(h, 2500) != null) return "sam";
        if (portOpen(h, GmsClient.PORT, 1500)) return "rcv";
        return "";
    }

    /** الأنواع اللي بتتشغّل من الواي فاي (Wake-on-LAN) وهي مقفولة. */
    static boolean wakesByWifi(String k) {
        return "lg".equals(k) || "sam".equals(k);
    }

    private static boolean portOpen(String h, int port, int timeout) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(h, port), timeout);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private String savedKind(String h) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("devices", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                if (h.equals(arr.getJSONObject(i).optString("host"))) return arr.getJSONObject(i).optString("kind", "");
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** بيمسح النوع المحفوظ لجهاز (بيخلي الـ kind فاضي) عشان الاتصال الجاي يفحص من الأول. */
    private void clearSavedKind(String h) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("devices", "[]"));
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (h.equals(o.optString("host"))) o.put("kind", "");
                out.put(o);
            }
            prefs.edit().putString("devices", out.toString()).apply();
            onLgLog("cleared saved kind for " + h + " after repeated failures; will re-probe");
        } catch (Exception ignored) { }
    }

    private void wakeLg() {
        final String h = host;
        final String macs = h == null ? null : prefs.getString("lgmac:" + h, null);
        if (macs == null || macs.isEmpty()) {
            onLgLog("wake: no MAC saved for " + h);
            emit(obj("type", "needMac"));
            return;
        }
        wakeUntil = System.currentTimeMillis() + 120000; // واي فاي التليفزيون ممكن ياخد دقيقة ونص عشان يرجع
        kick();
        emit(obj("type", "status", "state", "connecting", "host", h, "name", hostName));
        worker.execute(new Runnable() {
            public void run() {
                int ok = 0;
                // بنكرر الأمر كام مرة: كارت الواي فاي وهو نايم ممكن يفوّت أول رسالة
                for (int round = 0; round < 4; round++) {
                    for (String mac : macs.split(",")) {
                        try {
                            String via = LgClient.wake(mac.trim(), h);
                            if (round == 0) onLgLog("wake sent to " + mac.trim() + " from " + via);
                            ok++;
                        } catch (IOException e) {
                            if (round == 0) onLgLog("wake failed " + mac + ": " + e);
                        }
                    }
                    if (round == 0) emit(obj("type", "error", "msg", ok > 0 ? L.t("بنشغّل التليفزيون… بياخد حوالي 20 ثانية") : L.t("معرفناش نبعت أمر التشغيل")));
                    sleep(1500);
                }
            }
        });
    }

    private void remember(String h, String name, String k) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("devices", "[]"));
            JSONArray out = new JSONArray();
            out.put(new JSONObject().put("host", h).put("name", name).put("kind", k));
            for (int i = 0; i < arr.length() && out.length() < 8; i++) {
                if (!h.equals(arr.getJSONObject(i).optString("host"))) out.put(arr.getJSONObject(i));
            }
            prefs.edit().putString("devices", out.toString()).putString("last", h).apply();
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ Diagnostics

    private final java.util.LinkedList<String> diag = new java.util.LinkedList<>();

    void onLgLog(String line) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
        synchronized (diag) {
            diag.add(t + "  " + line);
            while (diag.size() > 120) diag.removeFirst();
        }
    }

    // -------------------------------------------------------------- Discovery

    private void startDiscovery() {
        found.clear();
        InetAddress me = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        me = a;
                        onLgLog("search: phone " + ni.getName() + " " + a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) { }
        if (me == null) onLgLog("search: phone has no Wi-Fi address!");
        stopDiscovery();
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicast = wifi.createMulticastLock("tvremote");
                multicast.setReferenceCounted(false);
                multicast.acquire();
            }
        } catch (Exception ignored) { }

        try {
            nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
            discovery = new NsdManager.DiscoveryListener() {
                public void onStartDiscoveryFailed(String t, int e) { }
                public void onStopDiscoveryFailed(String t, int e) { }
                public void onDiscoveryStarted(String t) { }
                public void onDiscoveryStopped(String t) { }
                public void onServiceLost(NsdServiceInfo s) { }
                public void onServiceFound(NsdServiceInfo s) {
                    synchronized (resolveQueue) {
                        resolveQueue.add(s);
                    }
                    resolveNext();
                }
            };
            nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (Exception e) {
            discovery = null;
        }

        // احتياطي: لو الراوتر بيمنع mDNS بندوّر على بورت 6466 في الشبكة كلها
        worker.execute(new Runnable() {
            public void run() {
                scanSubnet();
            }
        });
        worker.execute(new Runnable() {
            public void run() {
                ssdpLg();
            }
        });
        // ريسيفرات الدش (تايجر وغيره) بتعلن عن نفسها على UDP 25860
        worker.execute(new Runnable() {
            public void run() {
                GmsClient.listen(8000, new GmsClient.Found() {
                    public void onFound(String ip, GmsClient.Info info) {
                        foundTv(ip, info.model.isEmpty() ? L.t("ريسيفر") : info.model, "rcv");
                    }

                    public void onNote(String line) {
                        onLgLog("search: " + line);
                    }
                });
            }
        });
        worker.execute(new Runnable() {
            public void run() {
                sleep(9000);
                stopDiscovery();
                onLgLog("search: done, found " + found.size());
                emit(obj("type", "scanDone"));
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void resolveNext() {
        final NsdServiceInfo next;
        final int id;
        synchronized (resolveQueue) {
            if (resolving || resolveQueue.isEmpty() || nsd == null) return;
            resolving = true;
            next = resolveQueue.poll();
            id = ++resolveId;
        }
        // جهاز بطيء أو مابيردش: بعد 4 ثواني نسيبه ونكمل الباقي
        handler.postDelayed(new Runnable() {
            public void run() {
                if (resolveDone(id)) onLgLog("search: resolve timeout " + next.getServiceName());
            }
        }, 4000);
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                public void onResolveFailed(NsdServiceInfo s, int e) {
                    resolveDone(id);
                }

                public void onServiceResolved(NsdServiceInfo s) {
                    InetAddress a = s.getHost();
                    if (a != null) foundTv(a.getHostAddress(), s.getServiceName(), "atv");
                    resolveDone(id);
                }
            });
        } catch (Exception e) {
            resolveDone(id);
        }
    }

    /** الـ resolve رقم id خلص (أو اتلغى): نبدأ اللي بعده. false لو كان خلص قبل كده. */
    private boolean resolveDone(int id) {
        synchronized (resolveQueue) {
            if (!resolving || id != resolveId) return false;
            resolving = false;
        }
        resolveNext();
        return true;
    }

    private void foundTv(String ip, String name, String k) {
        if (ip == null || ip.contains(":")) return; // IPv4 بس
        boolean isNew = found.add(ip + "|" + name);
        if (isNew) onLgLog("search: found " + k + " " + ip + " " + name);
        if (isNew) emit(obj("type", "found", "host", ip, "name", name, "kind", k));
    }

    /** تليفزيونات LG بترد على SSDP (UPnP) بالخدمة دي. */
    private void ssdpLg() {
        java.net.DatagramSocket s = null;
        try {
            String req = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n"
                    + "ST: urn:lge-com:service:webos-second-screen:1\r\n\r\n";
            byte[] b = req.getBytes("UTF-8");
            s = new java.net.DatagramSocket();
            s.setSoTimeout(1000);
            InetAddress group = InetAddress.getByName("239.255.255.250");
            long end = System.currentTimeMillis() + 7000;
            int sent = 0;
            while (System.currentTimeMillis() < end) {
                if (sent < 3) { s.send(new java.net.DatagramPacket(b, b.length, group, 1900)); sent++; }
                byte[] buf = new byte[2048];
                java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                try {
                    s.receive(p);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                String res = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (!res.toLowerCase(java.util.Locale.US).contains("webos")) continue;
                final String ip = p.getAddress().getHostAddress();
                final String loc = header(res, "location");
                // وصف الجهاز (httpGet: 8 ثواني مهلة) بيتجاب في خيط لوحده عشان
                // مايوقفش استقبال ردود SSDP من باقي التليفزيونات.
                worker.execute(new Runnable() {
                    public void run() {
                        String name = "LG TV";
                        if (loc != null) {
                            try {
                                java.util.regex.Matcher m = java.util.regex.Pattern.compile("<friendlyName>([^<]+)</friendlyName>").matcher(httpGet(loc));
                                if (m.find()) name = m.group(1).replace("&amp;", "&").replace("[LG]", "LG").replace("webOS TV", "").replaceAll("\\s+", " ").trim();
                            } catch (Exception ignored) { }
                        }
                        foundTv(ip, name, "lg");
                    }
                });
            }
        } catch (Exception ignored) {
        } finally {
            if (s != null) s.close();
        }
    }

    private static String header(String res, String name) {
        for (String line : res.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return null;
    }

    private void scanSubnet() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    byte[] b = a.getAddress();
                    final String prefix = (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + ".";
                    final int self = b[3] & 0xFF;
                    ExecutorService pool = Executors.newFixedThreadPool(48);
                    for (int i = 1; i < 255; i++) {
                        if (i == self) continue;
                        final String ip = prefix + i;
                        pool.execute(new Runnable() {
                            public void run() {
                                String k = portOpen(ip, TvClient.REMOTE_PORT, 500) ? "atv"
                                        : (portOpen(ip, LgClient.portWs, 400) || portOpen(ip, LgClient.portWss, 400)) ? "lg"
                                        : portOpen(ip, SamsungClient.PORT_WS, 400) ? "sam"
                                        : portOpen(ip, GmsClient.PORT, 400) ? "rcv" : null;
                                if (k == null) return;
                                if ("sam".equals(k)) {
                                    // سامسونج بيقول اسمه بنفسه؛ ولو مردش يبقى مش سامسونج (بورت 8001 مفتوح لحاجة تانية)
                                    JSONObject inf = SamsungClient.info(ip, 3000);
                                    if (inf != null) foundTv(ip, SamsungClient.niceName(inf), "sam");
                                    return;
                                }
                                sleep(1500); // نستنى mDNS/SSDP يجيبوا الاسم الحقيقي
                                boolean known = false;
                                synchronized (found) {
                                    for (String f : found) if (f.startsWith(ip + "|")) known = true;
                                }
                                if (!known) foundTv(ip, "", k);
                            }
                        });
                    }
                    pool.shutdown();
                    pool.awaitTermination(8, TimeUnit.SECONDS);
                    pool.shutdownNow(); // الخيوط اللي لسه شغالة متفضلش معلّقة بعد المهلة
                }
            }
        } catch (Exception ignored) { }
    }

    private void stopDiscovery() {
        try {
            if (nsd != null && discovery != null) nsd.stopServiceDiscovery(discovery);
        } catch (Exception ignored) { }
        discovery = null;
        try {
            if (multicast != null && multicast.isHeld()) multicast.release();
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- helpers

    private void emit(final JSONObject o) {
        if (destroyed) return;
        runOnUiThread(new Runnable() {
            public void run() {
                if (destroyed || web == null) return;
                try {
                    web.evaluateJavascript("window.onTv&&window.onTv(" + o.toString() + ")", null);
                } catch (Exception ignored) { } // الـ WebView اتقفل
            }
        });
    }

    private static JSONObject obj(String... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put(kv[i], kv[i + 1] == null ? "" : kv[i + 1]);
        } catch (Exception ignored) { }
        return o;
    }

    private static String msg(Exception e) {
        Throwable t = e;
        while (t.getCause() != null && (t.getMessage() == null || t instanceof TvClient.HandshakeException)) t = t.getCause();
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    // ---------------------------------------------------------------- Update

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** بيقرا version.json من آخر release على GitHub ويقارنه بالنسخة المتسطبة. */
    private void checkUpdate(final boolean manual) {
        if (!manual && System.currentTimeMillis() - lastCheck < 60 * 1000) return;
        lastCheck = System.currentTimeMillis();
        worker.execute(new Runnable() {
            public void run() {
                try {
                    JSONObject v = new JSONObject(httpGet(RELEASE + "version.json?t=" + System.currentTimeMillis()));
                    int latest = v.getInt("versionCode");
                    int current = versionCode();
                    if (latest > current) {
                        updateCode = latest;
                        updateApk = v.optString("apk", RELEASE + "TV-Remote.apk");
                        updateSha256 = v.optString("sha256", "");
                        emit(obj("type", "update", "current", versionName(), "latest", v.optString("versionName", String.valueOf(latest))));
                    } else {
                        emit(obj("type", "noUpdate", "manual", manual ? "1" : ""));
                    }
                } catch (Exception e) {
                    if (manual) emit(obj("type", "error", "msg", L.t("معرفناش نشوف التحديثات — اتأكد من النت")));
                }
            }
        });
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setInstanceFollowRedirects(true);
        c.setUseCaches(false);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** SHA-256 لملف الـ APK اللي نزل (hex)؛ null لو معرفناش نقراه. */
    private String sha256Of(Uri uri) {
        if (uri == null) return null;
        InputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(java.util.Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (IOException ignored) { }
        }
    }

    /** بينزّل الـ APK الجديد ويفتح شاشة التثبيت. */
    private void startUpdate() {
        final String apk = updateApk;
        if (apk == null || downloading) return;
        downloading = true;
        worker.execute(new Runnable() {
            public void run() {
                try {
                    DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir != null) {
                        File[] old = dir.listFiles();
                        if (old != null) for (File f : old) if (f.getName().endsWith(".apk")) f.delete();
                    }
                    String name = "TV-Remote-" + updateCode + ".apk";
                    DownloadManager.Request r = new DownloadManager.Request(Uri.parse(apk))
                            .setTitle(L.t("ريموت TV — تحديث"))
                            .setMimeType("application/vnd.android.package-archive")
                            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                            .setDestinationInExternalFilesDir(MainActivity.this, Environment.DIRECTORY_DOWNLOADS, name);
                    long id = dm.enqueue(r);
                    while (true) {
                        sleep(400);
                        Cursor cur = dm.query(new DownloadManager.Query().setFilterById(id));
                        if (cur == null || !cur.moveToFirst()) throw new IOException(L.t("التحميل اتلغى"));
                        int status = cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        long done = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        long total = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                        cur.close();
                        if (status == DownloadManager.STATUS_SUCCESSFUL) break;
                        if (status == DownloadManager.STATUS_FAILED) throw new IOException(L.t("التحميل فشل"));
                        if (total > 0) emit(obj("type", "updateProgress", "pct", String.valueOf(done * 99 / total)));
                    }
                    emit(obj("type", "updateProgress", "pct", "100"));
                    final Uri uri = dm.getUriForDownloadedFile(id);
                    // تحقق من الـ APK قبل التثبيت — بس لو version.json فيه sha256
                    if (updateSha256 != null && !updateSha256.isEmpty()) {
                        String actual = sha256Of(uri);
                        if (actual == null || !actual.equalsIgnoreCase(updateSha256)) {
                            onLgLog("update: sha256 mismatch (expected " + updateSha256 + ", got " + actual + ")");
                            emit(obj("type", "updateError", "msg", L.t("التحديث مش مطابق — التحقق فشل، مش هنثبّته")));
                            return;
                        }
                    }
                    runOnUiThread(new Runnable() { public void run() { install(uri); } });
                } catch (Exception e) {
                    emit(obj("type", "updateError", "msg", msg(e) + L.t(" — هنفتحلك صفحة التحميل")));
                    sleep(1500);
                    runOnUiThread(new Runnable() {
                        public void run() {
                            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(apk))); } catch (Exception ignored) { }
                        }
                    });
                } finally {
                    downloading = false;
                }
            }
        });
    }

    private void install(Uri uri) {
        if (uri == null) return;
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            // أول مرة: لازم تسمح للتطبيق إنه يسطّب تحديثاته
            pendingInstall = uri;
            emit(obj("type", "error", "msg", L.t("فعّل \"السماح من المصدر ده\" وارجع للتطبيق")));
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
            return;
        }
        pendingInstall = null;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            emit(obj("type", "updateError", "msg", L.t("معرفناش نفتح التثبيت: ") + msg(e)));
        }
    }

    // زراير الصوت في الموبايل بتتحكم في صوت التليفزيون
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int k = event.getKeyCode();
        Remote c = remote;
        if ((k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) && c != null && c.isConnected()) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                final int code = k;
                send(new IoTask() { public void run(Remote t) throws IOException { t.sendKey(code, TvClient.SHORT); } });
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack?window.onBack():false", new android.webkit.ValueCallback<String>() {
            public void onReceiveValue(String handled) {
                if (!"true".equals(handled)) MainActivity.super.onBackPressed();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(idleDisconnect);
        RemoteService.stop(this); // التطبيق مفتوح: مش محتاجين الإشعار
        kick(); // لو الاتصال كان مقفول، نحاول على طول من غير انتظار
        emit(obj("type", "resume"));
        if (pendingInstall != null && (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls())) {
            install(pendingInstall);
        } else if (lastCheck != 0) {
            checkUpdate(false); // لما ترجع للتطبيق (بحد أقصى مرة في الدقيقة)
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        handler.removeCallbacks(idleDisconnect);
        // لو متوصل: الريموت يفضل في الإشعارات (وبيقفل لوحده بعد ساعة من غير استخدام)
        Remote r = remote;
        if (host != null && r != null && r.isConnected() && notifAllowed()) {
            try {
                lastUse = System.currentTimeMillis();
                RemoteService.start(this);
                return;
            } catch (Exception e) {
                onLgLog("notification failed: " + e);
            }
        }
        // غير كده: بنسيب الاتصال مفتوح دقيقة لو رجعت بسرعة، وبعدها نقفله عشان البطارية
        handler.postDelayed(idleDisconnect, 60000);
    }

    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable idleDisconnect = new Runnable() {
        public void run() {
            if (resumed || RemoteService.running) return;
            if (widgetAwake()) { handler.postDelayed(this, widgetUntil - System.currentTimeMillis() + 1000); return; }
            for (Dev d : devList()) {
                final Remote c = d.client;
                if (c != null && c.isConnected()) worker.execute(new Runnable() { public void run() { c.disconnect(); } });
            }
        }
    };

    @Override
    protected void onDestroy() {
        destroyed = true;
        for (Dev d : devList()) d.stop();
        kick();
        handler.removeCallbacks(idleDisconnect);
        RemoteService.stop(this);
        if (live == this) live = null;
        RemoteWidget.updateAll(this); // الزراير بقت تفتح التطبيق في الخلفية
        WearBridge.push(this);        // الساعة تعرض "افتح التطبيق على الموبايل"
        stopDiscovery();
        sender.shutdownNow();
        worker.shutdownNow();
        if (web != null) {
            try { web.destroy(); } catch (Exception ignored) { }
            web = null;
        }
        super.onDestroy();
    }
}
