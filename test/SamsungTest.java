package com.tvremote.app;

import org.json.JSONArray;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** بيجرب SamsungClient ضد fake_samsung.py: موافقة، token، زراير، كتابة، تطبيقات وأيقونات، صوت، وإعادة الاتصال بالـ token. */
public class SamsungTest {
    static volatile String token;
    static volatile int prompts;
    static volatile JSONArray apps;

    public static void main(String[] args) throws Exception {
        for (int round = 1; round <= 2; round++) {
            System.out.println("=== round " + round);
            final CountDownLatch connected = new CountDownLatch(1), vol = new CountDownLatch(1), icons = new CountDownLatch(1);
            TvClient.Listener l = new TvClient.Listener() {
                public void onConnected(String vendor, String model) { System.out.println("connected " + vendor + " " + model); connected.countDown(); }
                public void onDisconnected(String reason) { System.out.println("disconnected"); }
                public void onPower(boolean on) { System.out.println("power " + on); }
                public void onVolume(int level, int max, boolean muted) { System.out.println("volume " + level + "/" + max + " muted=" + muted); vol.countDown(); }
                public void onApp(String pkg) { }
            };
            LgClient.Events ev = new LgClient.Events() {
                public void onLgPrompt() { prompts++; System.out.println("prompt on TV"); }
                public void onLgKey(String k) { token = k; System.out.println("token " + k); }
                public void onLgMac(String mac) { System.out.println("mac " + mac); }
                public void onLgInputs(JSONArray in) { }
                public void onLgLog(String line) { System.out.println("log: " + line); }
                public void onLgChannel(String n, String name) { }
                public void onLgUnsigned() { }
                public void onLgApps(JSONArray a) {
                    apps = a;
                    int withIcon = 0;
                    for (int i = 0; i < a.length(); i++) if (!a.optJSONObject(i).optString("icon").isEmpty()) withIcon++;
                    System.out.println("apps " + a.length() + " icons " + withIcon);
                    if (withIcon == a.length()) icons.countDown();
                }
            };
            final SamsungClient tv = new SamsungClient(token, "Galaxy S25 Ultra", l, ev);
            Thread t = new Thread(new Runnable() {
                public void run() {
                    try { tv.runRemote("127.0.0.1"); } catch (Exception e) { System.out.println("ended: " + e); }
                }
            });
            t.start();
            if (!connected.await(15, TimeUnit.SECONDS)) throw new AssertionError("not connected");
            if (!icons.await(5, TimeUnit.SECONDS)) throw new AssertionError("icons missing");
            if (!vol.await(5, TimeUnit.SECONDS)) throw new AssertionError("no volume");
            String iconUrl = apps.optJSONObject(0).optString("icon");
            System.out.println("icon bytes " + SamsungClient.ICONS.get(iconUrl).length + " for " + iconUrl);
            tv.sendKey(19, TvClient.SHORT);
            tv.sendKey(23, TvClient.START_LONG);
            tv.sendKey(23, TvClient.END_LONG);
            tv.sendKey(85, TvClient.SHORT);
            tv.sendKey(85, TvClient.SHORT);
            tv.sendKey(24, TvClient.SHORT);
            tv.sendKey(9, TvClient.SHORT);
            tv.sendText("مرحبا hi");
            tv.launch("lg:3201907018807");
            tv.launch("lg:org.tizen.browser");
            tv.launch("https://youtu.be/dQw4w9WgXcQ");
            tv.launch("https://example.com/page");
            tv.setVolume(30);
            Thread.sleep(800);
            tv.disconnect();
            t.join(3000);
        }
        System.out.println("prompts=" + prompts + " (expected 1)");
        System.exit(prompts == 1 ? 0 : 1);
    }
}
