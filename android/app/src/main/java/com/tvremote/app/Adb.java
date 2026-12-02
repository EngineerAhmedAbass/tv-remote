package com.tvremote.app;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;

/**
 * عميل ADB صغير (على الشبكة، بورت 5555) — نفس اللي بيعمله "adb connect" من الكمبيوتر.
 * بنستخدمه في حاجتين بس: نجيب قايمة التطبيقات المتسطبة على Android TV، ونفتح تطبيق برقمه.
 *
 * أول مرة التليفزيون بيطلع رسالة "Allow USB debugging?" — لازم توافق (ويُفضّل "Always allow").
 * المفتاح بيتحفظ، فالمرات الجاية مفيش رسايل.
 */
public final class Adb {

    /** فين نحفظ المفتاح (SharedPreferences في التطبيق). */
    public interface KeyStore {
        String get(String k);

        void put(String k, String v);
    }

    /** بيتنادي لما التليفزيون يطلّع رسالة الموافقة. */
    public interface Prompt {
        void waitingForApproval();
    }

    public static class AdbException extends IOException {
        public final String reason; // refused | denied | timeout | proto

        AdbException(String reason, String msg) {
            super(msg);
            this.reason = reason;
        }
    }

    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f,
            CLSE = 0x45534c43, WRTE = 0x45545257;
    private static final int VERSION = 0x01000000, MAXDATA = 4096;

    private final Socket s;
    private final DataInputStream in;
    private final OutputStream out;
    private int nextLocal = 1;

    private Adb(Socket s) throws IOException {
        this.s = s;
        in = new DataInputStream(s.getInputStream());
        out = s.getOutputStream();
    }

    // ------------------------------------------------------------------ connect

    public static Adb connect(String host, int port, KeyStore ks, String name, Prompt prompt) throws IOException {
        KeyPair kp = keys(ks);
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), 4000);
        } catch (IOException e) {
            throw new AdbException("refused", "ADB port closed: " + e.getMessage());
        }
        Adb a = new Adb(s);
        try {
            s.setSoTimeout(8000);
            a.send(CNXN, VERSION, MAXDATA, ("host::" + name + "\0").getBytes(StandardCharsets.UTF_8));
            boolean signed = false, sentKey = false;
            while (true) {
                Msg m = a.read();
                if (m.cmd == CNXN) return a;
                if (m.cmd != AUTH || m.arg0 != 1) throw new AdbException("proto", "unexpected " + Integer.toHexString(m.cmd));
                if (!signed) {
                    signed = true;
                    a.send(AUTH, 2, 0, sign(kp.getPrivate(), m.data));
                } else if (!sentKey) {
                    // المفتاح جديد على التليفزيون: نبعته وهو يسأل المستخدم
                    sentKey = true;
                    a.send(AUTH, 3, 0, publicKey((RSAPublicKey) kp.getPublic(), name));
                    if (prompt != null) prompt.waitingForApproval();
                    s.setSoTimeout(60000);
                } else {
                    throw new AdbException("denied", "TV rejected the key");
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            a.close();
            throw new AdbException("timeout", "no answer from TV (approval not given?)");
        } catch (IOException e) {
            a.close();
            if (e instanceof AdbException) throw e;
            // التليفزيون بيقفل الاتصال لو المستخدم رفض أو الرسالة اتقفلت
            throw new AdbException("denied", "connection closed: " + e.getMessage());
        }
    }

    public void close() {
        try {
            s.close();
        } catch (IOException ignored) { }
    }

    // --------------------------------------------------------------------- shell

    /** يشغّل أمر ويرجّع كل اللي طبعه. */
    public String shell(String cmd) throws IOException {
        int local = nextLocal++;
        send(OPEN, local, 0, ("shell:" + cmd + "\0").getBytes(StandardCharsets.UTF_8));
        int remote = 0;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        s.setSoTimeout(15000);
        while (true) {
            Msg m = read();
            if (m.arg1 != local && m.cmd != CNXN) continue;
            if (m.cmd == OKAY) {
                remote = m.arg0;
            } else if (m.cmd == WRTE) {
                remote = m.arg0;
                if (bo.size() < 4_000_000) bo.write(m.data);
                send(OKAY, local, remote, new byte[0]);
            } else if (m.cmd == CLSE) {
                if (remote != 0) send(CLSE, local, remote, new byte[0]);
                break;
            }
        }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    /** التطبيقات اللي ليها أيقونة على شاشة التليفزيون الرئيسية. */
    public Set<String> launchableApps() throws IOException {
        Set<String> out = new LinkedHashSet<>();
        String q = shell("cmd package query-activities --brief -a android.intent.action.MAIN"
                + " -c android.intent.category.LEANBACK_LAUNCHER 2>/dev/null");
        Matcher m = Pattern.compile("(?m)^\\s*([A-Za-z][\\w]*(?:\\.[\\w]+)+)/").matcher(q);
        while (m.find()) out.add(m.group(1));
        Matcher m2 = Pattern.compile("packageName=([A-Za-z][\\w]*(?:\\.[\\w]+)+)").matcher(q);
        while (m2.find()) out.add(m2.group(1));
        if (out.isEmpty()) {
            // أجهزة قديمة: كل التطبيقات اللي اتسطبت (من غير تطبيقات النظام)
            Matcher p = Pattern.compile("package:([\\w.]+)").matcher(shell("pm list packages -3"));
            while (p.find()) out.add(p.group(1));
        }
        return out;
    }

    /** يفتح تطبيق (نفس ما تدوس على أيقونته في الشاشة الرئيسية). */
    public void launch(String pkg) throws IOException {
        if (!pkg.matches("[\\w.]+")) throw new IOException("bad package");
        String r = shell("monkey -p " + pkg + " -c android.intent.category.LEANBACK_LAUNCHER 1 2>&1");
        if (r.contains("No activities found")) shell("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1");
    }

    // ------------------------------------------------------------------ framing

    static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private void send(int cmd, int a0, int a1, byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte x : data) sum += x & 0xff;
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(~cmd).put(data);
        synchronized (out) {
            out.write(b.array());
            out.flush();
        }
    }

    private Msg read() throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int len = b.getInt();
        b.getInt();
        if (b.getInt() != ~m.cmd || len < 0 || len > 1 << 20) throw new AdbException("proto", "bad ADB header");
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    // --------------------------------------------------------------------- keys

    private static KeyPair keys(KeyStore ks) throws IOException {
        try {
            KeyFactory f = KeyFactory.getInstance("RSA");
            String pr = ks.get("adbPriv"), pu = ks.get("adbPub");
            if (pr != null && pu != null) {
                return new KeyPair(f.generatePublic(new X509EncodedKeySpec(unhex(pu))),
                        f.generatePrivate(new PKCS8EncodedKeySpec(unhex(pr))));
            }
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kp = g.generateKeyPair();
            ks.put("adbPriv", hex(kp.getPrivate().getEncoded()));
            ks.put("adbPub", hex(kp.getPublic().getEncoded()));
            return kp;
        } catch (Exception e) {
            throw new IOException("ADB key: " + e, e);
        }
    }

    private static final byte[] SHA1_DIGEST_INFO = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a,
            0x05, 0x00, 0x04, 0x14};

    /** توقيع الـ token زي adb بالظبط: RSA PKCS#1 v1.5 على SHA-1 DigestInfo + الـ token نفسه. */
    static byte[] sign(PrivateKey k, byte[] token) throws IOException {
        try {
            byte[] em = new byte[256];
            int t = SHA1_DIGEST_INFO.length + token.length;
            em[0] = 0;
            em[1] = 1;
            for (int i = 2; i < 256 - t - 1; i++) em[i] = (byte) 0xff;
            em[256 - t - 1] = 0;
            System.arraycopy(SHA1_DIGEST_INFO, 0, em, 256 - t, SHA1_DIGEST_INFO.length);
            System.arraycopy(token, 0, em, 256 - token.length, token.length);
            Cipher c = Cipher.getInstance("RSA/ECB/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, k);
            return c.doFinal(em);
        } catch (Exception e) {
            throw new IOException("ADB sign: " + e, e);
        }
    }

    /** المفتاح العام بصيغة أندرويد (struct RSAPublicKey) base64 + " اسم" + \0. */
    static byte[] publicKey(RSAPublicKey pub, String name) {
        int words = 64;
        BigInteger n = pub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.mod(r32).modInverse(r32).negate().mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        putLe(b, n);
        putLe(b, rr);
        b.putInt(pub.getPublicExponent().intValue());
        String s = base64(b.array()) + " " + name + "\0";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void putLe(ByteBuffer b, BigInteger v) {
        byte[] be = v.toByteArray(); // big-endian، ممكن يبقى فيه صفر زيادة في الأول
        byte[] le = new byte[256];
        for (int i = 0; i < 256 && i < be.length; i++) le[i] = be[be.length - 1 - i];
        b.put(le);
    }

    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    static String base64(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d.length; i += 3) {
            int b0 = d[i] & 0xff, b1 = i + 1 < d.length ? d[i + 1] & 0xff : 0, b2 = i + 2 < d.length ? d[i + 2] & 0xff : 0;
            int v = (b0 << 16) | (b1 << 8) | b2;
            sb.append(B64[(v >> 18) & 63]).append(B64[(v >> 12) & 63]);
            sb.append(i + 1 < d.length ? B64[(v >> 6) & 63] : '=');
            sb.append(i + 2 < d.length ? B64[v & 63] : '=');
        }
        return sb.toString();
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static byte[] unhex(String s) {
        byte[] d = new byte[s.length() / 2];
        for (int i = 0; i < d.length; i++) d[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return d;
    }
}
