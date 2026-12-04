package com.tvremote.wear;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.wear.remote.interactions.RemoteActivityHelper;

import com.google.android.gms.tasks.OnSuccessListener;
import com.google.android.gms.wearable.MessageClient;
import com.google.android.gms.wearable.MessageEvent;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * الريموت على الساعة. الساعة مش بتكلم التليفزيون: بتبعت الزرار للموبايل (Bluetooth)
 * والموبايل بيبعته للتليفزيون. الموبايل بيبعت الحالة (الجهاز، متوصل ولا لأ، الصوت).
 *
 * الصفحة 1: الأسهم و OK ورجوع والرئيسية والتشغيل — والـ bezel بيغيّر الصوت.
 * الصفحة 2 (اسحب شمال): تشغيل/إيقاف، كتم، قناة +/-.
 * دوسة على اسم الجهاز: اختار جهاز تاني.
 */
public class WatchActivity extends Activity implements MessageClient.OnMessageReceivedListener {

    static final String HELLO = "/tv/hello";
    static final String KEY = "/tv/key";
    static final String PICK = "/tv/pick";
    static final String STATE = "/tv/state";

    // ألوان الثيم الفيروزي (نفس التطبيق)
    static final int BG = 0xFF060B0E, PANEL = 0xFF1B2B33, ACCENT = 0xFF2FE0CF, TEXT = 0xFFEEF6F7,
            MUTED = 0xFF8AA0A8, GREEN = 0xFF2FD27F, ORANGE = 0xFFF5B942, GREY = 0xFF8A93A6, RED = 0xFFFF4D5E;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private int S; // قطر الشاشة بالبكسل
    private FrameLayout root, page1, page2, picker, message;
    private LinearLayout pickerList;
    private TextView nameText, kindText, volText, msgText, msgButton, pageDots;
    private View nameDot;
    private int page = 0;
    private GestureDetector swipe;
    private float rotary;
    private boolean gotState;
    private JSONObject state = new JSONObject();
    private final List<String> nodes = new ArrayList<>();

    // ---------------------------------------------------------------- اللغة
    /** لغة التطبيق على الموبايل (لحد ما توصل: لغة الساعة). */
    private boolean en = !"ar".equals(java.util.Locale.getDefault().getLanguage());
    private final List<Object[]> texts = new ArrayList<>(); // {TextView, عربي, English}

    private String tr(String ar, String english) {
        return en ? english : ar;
    }

    /** نص بيتغير مع اللغة. */
    private TextView trLabel(String ar, String english, float sp, int color, boolean bold) {
        TextView t = label(tr(ar, english), sp, color, bold);
        texts.add(new Object[]{t, ar, english});
        return t;
    }

    private void applyLang() {
        for (Object[] o : texts) ((TextView) o[0]).setText(tr((String) o[1], (String) o[2]));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        S = Math.min(dm.widthPixels, dm.heightPixels);
        buildUi();
        swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || picker.getVisibility() == View.VISIBLE || message.getVisibility() == View.VISIBLE) return false;
                float dx = e2.getX() - e1.getX(), dy = e2.getY() - e1.getY();
                if (Math.abs(dx) < S * 0.18f || Math.abs(dx) < Math.abs(dy) * 1.3f) return false;
                showPage(dx < 0 ? 1 : 0);
                return true;
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        Wearable.getMessageClient(this).addListener(this);
        hello();
    }

    @Override
    protected void onPause() {
        super.onPause();
        Wearable.getMessageClient(this).removeListener(this);
        ui.removeCallbacksAndMessages(null);
    }

    // ------------------------------------------------------------ الكلام مع الموبايل

    /** اطلب الحالة من الموبايل؛ لو مردش في 3 ثواني نعرض رسالة. */
    private void hello() {
        gotState = false;
        send(HELLO, "");
        ui.postDelayed(new Runnable() {
            public void run() {
                if (!gotState) showMessage(nodes.isEmpty()
                        ? tr("الموبايل مش متوصل بالساعة", "The phone isn't connected to the watch")
                        : tr("تطبيق الريموت مقفول على الموبايل", "The remote app is closed on the phone"), !nodes.isEmpty());
            }
        }, 3000);
    }

    private void send(final String path, final String data) {
        Wearable.getNodeClient(this).getConnectedNodes().addOnSuccessListener(new OnSuccessListener<List<Node>>() {
            public void onSuccess(List<Node> list) {
                nodes.clear();
                for (Node n : list) {
                    nodes.add(n.getId());
                    Wearable.getMessageClient(WatchActivity.this)
                            .sendMessage(n.getId(), path, data.getBytes(StandardCharsets.UTF_8));
                }
            }
        });
    }

    @Override
    public void onMessageReceived(MessageEvent e) {
        if (!STATE.equals(e.getPath())) return;
        final String json = new String(e.getData(), StandardCharsets.UTF_8);
        ui.post(new Runnable() {
            public void run() {
                try {
                    gotState = true;
                    state = new JSONObject(json);
                    render();
                } catch (Exception ignored) { }
            }
        });
    }

    private void key(int code) {
        buzz();
        send(KEY, String.valueOf(code));
    }

    // ------------------------------------------------------------------ الحالة

    private void render() {
        if ("closed".equals(state.optString("app"))) {
            showMessage(tr("تطبيق الريموت مقفول على الموبايل", "The remote app is closed on the phone"), true);
            return;
        }
        boolean wasEn = en;
        en = "en".equals(state.optString("lang"));
        if (en != wasEn) applyLang();
        message.setVisibility(View.GONE);
        String name = state.optString("name", "");
        nameText.setText(name.isEmpty() ? tr("اختار جهاز", "Choose a device") : name);
        String kind = state.optString("kind", "");
        kindText.setText(kindLabel(kind));
        kindText.setBackground(round(kindColor(kind), dp(4)));
        kindText.setVisibility(kind.isEmpty() ? View.GONE : View.VISIBLE);
        nameDot.setBackground(circle(stateColor(state.optString("state"))));
        int vol = state.optInt("vol", -1);
        volText.setText(vol >= 0 ? "🔊 " + vol : "🔊");
        if (picker.getVisibility() == View.VISIBLE) fillPicker();
    }

    private static String kindLabel(String k) {
        return "lg".equals(k) ? "LG" : "sam".equals(k) ? "SAM" : "rcv".equals(k) ? "RCV" : k.isEmpty() ? "" : "TV";
    }

    private static int kindColor(String k) {
        return "lg".equals(k) ? 0xFFA50034 : "sam".equals(k) ? 0xFF1428A0 : "rcv".equals(k) ? 0xFF0B7A75 : 0xFF2F6FD6;
    }

    private static int stateColor(String st) {
        return "connected".equals(st) ? GREEN : "connecting".equals(st) ? ORANGE : GREY;
    }

    private void showMessage(String text, boolean canOpen) {
        msgText.setText(text);
        msgButton.setVisibility(canOpen ? View.VISIBLE : View.GONE);
        message.setVisibility(View.VISIBLE);
    }

    /** يفتح تطبيق الريموت على الموبايل، وبعدها نسأل عن الحالة تاني. */
    private void openOnPhone() {
        buzz();
        msgText.setText(tr("بص على الموبايل…", "Check your phone…"));
        try {
            Intent i = new Intent(Intent.ACTION_VIEW)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .setData(Uri.parse("tvremote://open"));
            new RemoteActivityHelper(this, Executors.newSingleThreadExecutor()).startRemoteActivity(i, null);
        } catch (Exception e) {
            msgText.setText(tr("افتح تطبيق الريموت على الموبايل", "Open the remote app on the phone"));
        }
        ui.postDelayed(new Runnable() { public void run() { hello(); } }, 4000);
    }

    // ------------------------------------------------------------ إدخال الساعة

    /** الـ bezel (أو الـ crown): الصوت. مع عقارب الساعة = علّي. */
    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            rotary += -ev.getAxisValue(MotionEvent.AXIS_SCROLL);
            while (rotary >= 1f) { rotary -= 1f; key(24); bumpVolume(1); }
            while (rotary <= -1f) { rotary += 1f; key(25); bumpVolume(-1); }
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    /** نحرّك الرقم على طول (الرقم الحقيقي بييجي من الموبايل بعدها). */
    private void bumpVolume(int d) {
        int vol = state.optInt("vol", -1);
        if (vol < 0) return;
        vol = Math.max(0, Math.min(state.optInt("max", 100), vol + d));
        try { state.put("vol", vol); } catch (Exception ignored) { }
        volText.setText("🔊 " + vol);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (swipe != null && swipe.onTouchEvent(ev)) {
            MotionEvent cancel = MotionEvent.obtain(ev);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancel); // منبعتش الدوسة للزرار اللي السحب بدأ عليه
            cancel.recycle();
            return true;
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void onBackPressed() {
        if (picker.getVisibility() == View.VISIBLE) { picker.setVisibility(View.GONE); return; }
        if (page == 1) { showPage(0); return; }
        super.onBackPressed();
    }

    private void showPage(int p) {
        page = p;
        page1.setVisibility(p == 0 ? View.VISIBLE : View.GONE);
        page2.setVisibility(p == 1 ? View.VISIBLE : View.GONE);
        pageDots.setText(p == 0 ? "● ○" : "○ ●");
    }

    private void buzz() {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) v.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int pct(float f) {
        return Math.round(S * f);
    }

    private static GradientDrawable circle(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }

    private static GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private TextView label(String text, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    /** زرار دايرة: نص/رمز وكود الزرار. */
    private TextView button(String text, int size, int bg, int fg, float sp, final int code) {
        TextView t = label(text, sp, fg, true);
        GradientDrawable g = circle(bg);
        g.setStroke(dp(1), 0x14FFFFFF);
        t.setBackground(g);
        t.setLayoutParams(new FrameLayout.LayoutParams(size, size));
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { key(code); }
        });
        return t;
    }

    private static FrameLayout.LayoutParams at(int w, int h, int gravity, int x, int y) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.leftMargin = x;
        p.topMargin = y;
        return p;
    }

    private void buildUi() {
        root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF0F3F3B, BG, BG});
        bg.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        bg.setGradientRadius(S * 0.62f);
        bg.setGradientCenter(0.5f, 0.3f);
        root.setBackground(bg);
        setContentView(root);

        // اسم الجهاز (دوسة = اختار جهاز)
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable hb = round(0x1F2FE0CF, dp(99));
        hb.setStroke(dp(1), 0x592FE0CF);
        head.setBackground(hb);
        nameDot = new View(this);
        nameDot.setBackground(circle(GREY));
        head.addView(nameDot, new LinearLayout.LayoutParams(dp(7), dp(7)));
        nameText = label("…", 13, TEXT, true);
        nameText.setSingleLine(true);
        nameText.setMaxWidth(pct(0.42f));
        nameText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        np.leftMargin = dp(6);
        np.rightMargin = dp(6);
        head.addView(nameText, np);
        kindText = label("", 9, Color.WHITE, true);
        kindText.setPadding(dp(4), 0, dp(4), 0);
        head.addView(kindText);
        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { buzz(); fillPicker(); picker.setVisibility(View.VISIBLE); }
        });
        root.addView(head, at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, pct(0.085f)));

        // ---------------- الصفحة 1: الأسهم
        page1 = new FrameLayout(this);
        root.addView(page1, new FrameLayout.LayoutParams(S, S, Gravity.CENTER));
        int pad = pct(0.5f);
        FrameLayout padView = new FrameLayout(this);
        GradientDrawable pb = circle(0xFF10232A);
        pb.setStroke(dp(1), 0x382FE0CF);
        padView.setBackground(pb);
        page1.addView(padView, at(pad, pad, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, pct(0.27f)));
        int ar = pct(0.13f);
        padView.addView(button("▲", ar, Color.TRANSPARENT, TEXT, 17, 19), at(ar, ar, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, dp(2)));
        padView.addView(button("▼", ar, Color.TRANSPARENT, TEXT, 17, 20), at(ar, ar, Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM, 0, 0));
        padView.addView(button("◀", ar, Color.TRANSPARENT, TEXT, 17, 21), at(ar, ar, Gravity.CENTER_VERTICAL | Gravity.LEFT, dp(2), 0));
        padView.addView(button("▶", ar, Color.TRANSPARENT, TEXT, 17, 22), at(ar, ar, Gravity.CENTER_VERTICAL | Gravity.RIGHT, 0, 0));
        int ok = pct(0.21f);
        padView.addView(button("OK", ok, ACCENT, 0xFF05201D, 18, 23), at(ok, ok, Gravity.CENTER, 0, 0));

        int sb = pct(0.13f);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        String[] glyph = {"↩", "⌂", "⏻"};
        int[] codes = {4, 3, 26};
        for (int i = 0; i < 3; i++) {
            TextView b = button(glyph[i], sb, PANEL, i == 2 ? RED : TEXT, 16, codes[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sb, sb);
            lp.leftMargin = lp.rightMargin = dp(5);
            row.addView(b, lp);
        }
        page1.addView(row, at(ViewGroup.LayoutParams.WRAP_CONTENT, sb, Gravity.CENTER_HORIZONTAL | Gravity.TOP, 0, pct(0.79f)));
        volText = label("🔊", 11, ACCENT, true);
        page1.addView(volText, at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.LEFT | Gravity.TOP, pct(0.06f), pct(0.48f)));

        // ---------------- الصفحة 2: الميديا
        page2 = new FrameLayout(this);
        page2.setVisibility(View.GONE);
        root.addView(page2, new FrameLayout.LayoutParams(S, S, Gravity.CENTER));
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        String[][] tiles = {{"⏯", "تشغيل/إيقاف", "Play / pause", "85"}, {"🔇", "كتم", "Mute", "164"},
                {"⌃", "قناة +", "Channel +", "166"}, {"⌄", "قناة −", "Channel −", "167"},
                {"📺", "المصدر", "Source", "178"}};
        int tw = pct(0.28f), th = pct(0.17f);
        for (int r = 0; r < 3; r++) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_HORIZONTAL);
            for (int c = 0; c < 2 && r * 2 + c < tiles.length; c++) {
                final String[] t = tiles[r * 2 + c];
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER);
                boolean acc = r == 0 && c == 0;
                GradientDrawable tb = round(acc ? 0x242FE0CF : PANEL, dp(18));
                tb.setStroke(dp(1), acc ? 0x732FE0CF : 0x12FFFFFF);
                tile.setBackground(tb);
                tile.addView(label(t[0], 18, acc ? ACCENT : TEXT, true));
                tile.addView(trLabel(t[1], t[2], 9, MUTED, false));
                tile.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) { key(Integer.parseInt(t[3])); }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(tw, th);
                lp.setMargins(dp(4), dp(4), dp(4), dp(4));
                line.addView(tile, lp);
            }
            grid.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        page2.addView(grid, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        pageDots = label("● ○", 8, ACCENT, false);
        root.addView(pageDots, at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM, 0, 0));
        ((FrameLayout.LayoutParams) pageDots.getLayoutParams()).bottomMargin = pct(0.035f);

        // ---------------- اختيار الجهاز
        picker = new FrameLayout(this);
        picker.setBackgroundColor(0xF2060B0E);
        picker.setVisibility(View.GONE);
        picker.setClickable(true);
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        pickerList = new LinearLayout(this);
        pickerList.setOrientation(LinearLayout.VERTICAL);
        pickerList.setPadding(pct(0.15f), pct(0.12f), pct(0.15f), pct(0.15f));
        sv.addView(pickerList);
        picker.addView(sv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(picker, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------------- رسالة (الموبايل مقفول / مش متوصل)
        message = new FrameLayout(this);
        message.setBackgroundColor(BG);
        message.setClickable(true);
        LinearLayout mc = new LinearLayout(this);
        mc.setOrientation(LinearLayout.VERTICAL);
        mc.setGravity(Gravity.CENTER);
        mc.setPadding(pct(0.14f), 0, pct(0.14f), 0);
        mc.addView(label("📱", 30, TEXT, false));
        msgText = label(tr("بيوصل بالموبايل…", "Connecting to the phone…"), 13, MUTED, false);
        msgText.setPadding(0, dp(8), 0, dp(12));
        mc.addView(msgText);
        msgButton = trLabel("افتح على الموبايل", "Open on phone", 13, 0xFF05201D, true);
        msgButton.setBackground(round(ACCENT, dp(99)));
        msgButton.setPadding(dp(16), dp(8), dp(16), dp(8));
        msgButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openOnPhone(); }
        });
        mc.addView(msgButton);
        message.addView(mc, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        msgButton.setVisibility(View.GONE);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void fillPicker() {
        pickerList.removeAllViews();
        pickerList.addView(label(tr("اختار جهاز", "Choose a device"), 13, MUTED, true), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));
        JSONArray list = state.optJSONArray("devices");
        String cur = state.optString("host");
        if (list == null || list.length() == 0) {
            pickerList.addView(label(tr("مفيش أجهزة متوصلة على الموبايل", "No devices connected on the phone"), 12, MUTED, false));
            return;
        }
        for (int i = 0; i < list.length(); i++) {
            final JSONObject d = list.optJSONObject(i);
            if (d == null) continue;
            boolean on = cur.equals(d.optString("host"));
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(12), dp(10), dp(12), dp(10));
            GradientDrawable rb = round(on ? 0x292FE0CF : PANEL, dp(16));
            rb.setStroke(dp(1), on ? ACCENT : 0x10FFFFFF);
            r.setBackground(rb);
            View dot = new View(this);
            dot.setBackground(circle(stateColor(d.optString("state"))));
            r.addView(dot, new LinearLayout.LayoutParams(dp(7), dp(7)));
            String nm = d.optString("name", "");
            TextView t = label(nm.isEmpty() ? d.optString("host") : nm, 13, TEXT, true);
            t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            t.setSingleLine(true);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            tp.leftMargin = tp.rightMargin = dp(8);
            r.addView(t, tp);
            String k = d.optString("kind");
            TextView kb = label(kindLabel(k), 9, Color.WHITE, true);
            kb.setPadding(dp(4), 0, dp(4), 0);
            kb.setBackground(round(kindColor(k), dp(4)));
            r.addView(kb);
            r.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    buzz();
                    send(PICK, d.optString("host"));
                    picker.setVisibility(View.GONE);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            pickerList.addView(r, lp);
        }
    }
}
