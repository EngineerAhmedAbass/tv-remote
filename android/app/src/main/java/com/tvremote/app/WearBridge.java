package com.tvremote.app;

import android.content.Context;

import com.google.android.gms.tasks.OnSuccessListener;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import com.google.android.gms.wearable.WearableListenerService;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * الجسر بين الموبايل والساعة (Galaxy Watch / Wear OS).
 *
 * الساعة → الموبايل:  /tv/hello (ابعتلي الحالة)، /tv/key + KEYCODE، /tv/pick + IP الجهاز
 * الموبايل → الساعة:  /tv/state + JSON (اسم الجهاز وحالته والصوت والأجهزة)
 *
 * الزراير بتعدّي على نفس طريق الويدجت (MainActivity.widgetKey): لو مش متوصل بيوصل ويبعت.
 */
public class WearBridge extends WearableListenerService {

    static final String HELLO = "/tv/hello";
    static final String KEY = "/tv/key";
    static final String PICK = "/tv/pick";
    static final String STATE = "/tv/state";

    private static volatile String lastSent = "";

    @Override
    public void onMessageReceived(MessageEvent e) {
        String path = e.getPath();
        String data = new String(e.getData(), StandardCharsets.UTF_8);
        getSharedPreferences("remote", MODE_PRIVATE).edit().putBoolean("wearSeen", true).apply();
        MainActivity a = MainActivity.live;
        if (a == null) {
            // التطبيق مقفول على الموبايل: الساعة بتعرض زرار "افتحه على الموبايل"
            send(this, e.getSourceNodeId(), closedState());
            return;
        }
        if (KEY.equals(path)) {
            try {
                a.widgetKey(Integer.parseInt(data.trim()));
            } catch (NumberFormatException ignored) { }
        } else if (PICK.equals(path)) {
            a.wearPick(data.trim());
        }
        lastSent = ""; // ابعت الحالة الحالية حتى لو متغيرتش
        push(this);
    }

    private static String closedState() {
        try {
            return new JSONObject().put("app", "closed").toString();
        } catch (Exception e) {
            return "{\"app\":\"closed\"}";
        }
    }

    /** ابعت الحالة لكل الساعات المتوصلة (لو اتغيرت). */
    static void push(Context c) {
        try {
            final Context app = c.getApplicationContext();
            if (!app.getSharedPreferences("remote", MODE_PRIVATE).getBoolean("wearSeen", false)) return; // مفيش ساعة
            MainActivity a = MainActivity.live;
            final String json = a != null ? a.wearState() : closedState();
            if (json.equals(lastSent)) return;
            lastSent = json;
            Wearable.getNodeClient(app).getConnectedNodes().addOnSuccessListener(new OnSuccessListener<List<Node>>() {
                public void onSuccess(List<Node> nodes) {
                    for (Node n : nodes) send(app, n.getId(), json);
                }
            });
        } catch (Throwable ignored) {
            // من غير Google Play Services: مفيش ساعة، عادي
        }
    }

    private static void send(Context c, String node, String json) {
        try {
            Wearable.getMessageClient(c).sendMessage(node, STATE, json.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) { }
    }
}
