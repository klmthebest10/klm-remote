package com.klm.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TimeZone;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Protokol lokal BroadLink (RM Mini 3, RM4 Mini, RM4 Pro) lewat UDP port 80. */
public class Broadlink {
    private static final byte[] KEY0 = hex("097628343fe99e23765c1513accf8b02");
    private static final byte[] IV = hex("562e17996d093d28ddb3ba695a2e6f58");
    private static final double TICK = 32.84; // mikrodetik per satuan pulsa BroadLink

    public String ip;
    public byte[] mac;      // 6 byte, urutan seperti di paket
    public int devtype;
    private byte[] key = KEY0.clone();
    private byte[] id = new byte[4];
    private int count = new Random().nextInt(0xFFFF);
    public boolean authed = false;

    /* ---------- util ---------- */
    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static int sum(byte[] b, int from, int to) {
        int s = 0xBEAF;
        for (int i = from; i < to; i++) s += b[i] & 0xFF;
        return s & 0xFFFF;
    }

    private static void le16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private byte[] aes(int mode, byte[] data) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new IvParameterSpec(IV));
        return c.doFinal(data);
    }

    static InetAddress localIPv4() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a;
            }
        } catch (Exception ignored) { }
        return null;
    }

    /* ---------- cari perangkat ---------- */
    public static JSONArray discover(String target, int timeoutMs) throws Exception {
        JSONArray out = new JSONArray();
        DatagramSocket sock = new DatagramSocket();
        try {
            sock.setBroadcast(true);
            sock.setSoTimeout(timeoutMs);
            byte[] p = new byte[0x30];
            Calendar cal = Calendar.getInstance();
            int tz = TimeZone.getDefault().getRawOffset() / 3600000;
            p[0x08] = (byte) tz; p[0x09] = (byte) (tz >> 8); p[0x0a] = (byte) (tz >> 16); p[0x0b] = (byte) (tz >> 24);
            le16(p, 0x0c, cal.get(Calendar.YEAR));
            p[0x0e] = (byte) cal.get(Calendar.MINUTE);
            p[0x0f] = (byte) cal.get(Calendar.HOUR_OF_DAY);
            p[0x10] = (byte) (cal.get(Calendar.YEAR) % 100);
            p[0x11] = (byte) (((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1);
            p[0x12] = (byte) cal.get(Calendar.DAY_OF_MONTH);
            p[0x13] = (byte) (cal.get(Calendar.MONTH) + 1);
            InetAddress me = localIPv4();
            if (me != null) {
                byte[] a = me.getAddress();
                p[0x18] = a[3]; p[0x19] = a[2]; p[0x1a] = a[1]; p[0x1b] = a[0];
            }
            le16(p, 0x1c, sock.getLocalPort());
            p[0x26] = 6;
            le16(p, 0x20, sum(p, 0, p.length));

            InetAddress dst = InetAddress.getByName(target == null || target.isEmpty() ? "255.255.255.255" : target);
            sock.send(new DatagramPacket(p, p.length, dst, 80));

            long end = System.currentTimeMillis() + timeoutMs;
            List<String> seen = new ArrayList<>();
            while (System.currentTimeMillis() < end) {
                byte[] buf = new byte[1024];
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try { sock.receive(r); } catch (java.net.SocketTimeoutException e) { break; }
                if (r.getLength() < 0x40) continue;
                byte[] m = new byte[6];
                System.arraycopy(buf, 0x3a, m, 0, 6);
                String macHex = toHex(m);
                if (seen.contains(macHex)) continue;
                seen.add(macHex);
                int dt = (buf[0x34] & 0xFF) | ((buf[0x35] & 0xFF) << 8);
                StringBuilder name = new StringBuilder();
                for (int i = 0x40; i < r.getLength() && buf[i] != 0; i++) name.append((char) buf[i]);
                JSONObject o = new JSONObject();
                o.put("ip", r.getAddress().getHostAddress());
                o.put("mac", macHex);
                o.put("devtype", dt);
                o.put("name", name.toString().trim());
                out.put(o);
                if (target != null && !target.isEmpty()) break;
            }
        } finally {
            sock.close();
        }
        return out;
    }

    /* ---------- kirim paket terenkripsi ---------- */
    private byte[] sendPacket(int type, byte[] payload) throws Exception {
        count = ((count + 1) | 0x8000) & 0xFFFF;
        int pad = (16 - payload.length % 16) % 16;
        byte[] pl = new byte[payload.length + pad];
        System.arraycopy(payload, 0, pl, 0, payload.length);

        byte[] h = new byte[0x38];
        byte[] magic = hex("5aa5aa555aa5aa55");
        System.arraycopy(magic, 0, h, 0, 8);
        le16(h, 0x24, devtype);
        le16(h, 0x26, type);
        le16(h, 0x28, count);
        System.arraycopy(mac, 0, h, 0x2a, 6);
        System.arraycopy(id, 0, h, 0x30, 4);
        le16(h, 0x34, sum(payload, 0, payload.length));

        byte[] enc = aes(Cipher.ENCRYPT_MODE, pl);
        byte[] pkt = new byte[h.length + enc.length];
        System.arraycopy(h, 0, pkt, 0, h.length);
        System.arraycopy(enc, 0, pkt, h.length, enc.length);
        le16(pkt, 0x20, sum(pkt, 0, pkt.length));

        DatagramSocket sock = new DatagramSocket();
        try {
            sock.setSoTimeout(4000);
            InetAddress dst = InetAddress.getByName(ip);
            byte[] buf = new byte[2048];
            DatagramPacket r = new DatagramPacket(buf, buf.length);
            Exception last = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                sock.send(new DatagramPacket(pkt, pkt.length, dst, 80));
                try { sock.receive(r); last = null; break; } catch (java.net.SocketTimeoutException e) { last = e; }
            }
            if (last != null) throw new Exception("BroadLink tidak menjawab (" + ip + ")");
            int len = r.getLength();
            if (len < 0x38) throw new Exception("Jawaban BroadLink terlalu pendek");
            int err = (short) ((buf[0x22] & 0xFF) | ((buf[0x23] & 0xFF) << 8));
            if (err != 0) throw new BlError(err);
            int encLen = (len - 0x38) / 16 * 16;
            if (encLen <= 0) return new byte[0];
            byte[] e = new byte[encLen];
            System.arraycopy(buf, 0x38, e, 0, encLen);
            return aes(Cipher.DECRYPT_MODE, e);
        } finally {
            sock.close();
        }
    }

    public static class BlError extends Exception {
        public final int code;
        BlError(int c) { super("Kode error BroadLink " + c); code = c; }
    }

    public void auth() throws Exception {
        key = KEY0.clone();
        id = new byte[4];
        byte[] p = new byte[0x50];
        for (int i = 0x04; i < 0x14; i++) p[i] = 0x31;
        p[0x1e] = 0x01;
        p[0x2d] = 0x01;
        byte[] n = "KLM Remote".getBytes();
        System.arraycopy(n, 0, p, 0x30, Math.min(n.length, 0x10));
        byte[] r = sendPacket(0x65, p);
        if (r.length < 0x14) throw new Exception("Gagal autentikasi BroadLink");
        System.arraycopy(r, 0, id, 0, 4);
        byte[] k = new byte[16];
        System.arraycopy(r, 4, k, 0, 16);
        key = k;
        authed = true;
    }

    /** RM4 dan RM Mini 3 versi baru memakai awalan panjang 2 byte. */
    private boolean isRm4() { return devtype >= 0x5000; }

    private byte[] command(int cmd, byte[] data) throws Exception {
        if (!authed) auth();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (isRm4()) {
            int l = data.length + 4;
            b.write(l & 0xFF); b.write((l >> 8) & 0xFF);
        }
        b.write(cmd & 0xFF); b.write((cmd >> 8) & 0xFF); b.write((cmd >> 16) & 0xFF); b.write((cmd >> 24) & 0xFF);
        b.write(data);
        byte[] r = sendPacket(0x6a, b.toByteArray());
        int skip = isRm4() ? 6 : 4;
        if (r.length <= skip) return new byte[0];
        byte[] out = new byte[r.length - skip];
        System.arraycopy(r, skip, out, 0, out.length);
        return out;
    }

    /* ---------- IR ---------- */
    public static byte[] pulsesToData(int[] pulses, int repeat) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int us : pulses) {
            int t = (int) (us / TICK);
            if (t < 1) t = 1;
            if (t > 255) { b.write(0); b.write((t >> 8) & 0xFF); b.write(t & 0xFF); }
            else b.write(t);
        }
        byte[] body = b.toByteArray();
        byte[] out = new byte[body.length + 4];
        out[0] = 0x26;
        out[1] = (byte) repeat;
        out[2] = (byte) (body.length & 0xFF);
        out[3] = (byte) ((body.length >> 8) & 0xFF);
        System.arraycopy(body, 0, out, 4, body.length);
        return out;
    }

    public static JSONArray dataToPulses(byte[] d) {
        JSONArray a = new JSONArray();
        if (d.length < 4) return a;
        int len = (d[2] & 0xFF) | ((d[3] & 0xFF) << 8);
        int end = Math.min(d.length, 4 + len);
        int i = 4;
        while (i < end) {
            int v = d[i++] & 0xFF;
            if (v == 0) {
                if (i + 1 >= end) break;
                v = ((d[i] & 0xFF) << 8) | (d[i + 1] & 0xFF);
                i += 2;
            }
            a.put(Math.round(v * TICK));
        }
        return a;
    }

    public void sendIr(int[] pulses, int repeat) throws Exception {
        command(0x02, pulsesToData(pulses, repeat));
    }

    public JSONArray learn(int seconds) throws Exception {
        command(0x03, new byte[0]);
        long end = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < end) {
            Thread.sleep(1000);
            try {
                byte[] r = command(0x04, new byte[0]);
                if (r.length > 4 && (r[0] & 0xFF) == 0x26) return dataToPulses(r);
            } catch (BlError e) {
                // belum ada sinyal tertangkap, tunggu lagi
            }
        }
        throw new Exception("Waktu habis, tidak ada sinyal remote tertangkap");
    }
}
