package tr.taktiktelsiz.a7;

import android.app.Activity;
import android.os.Build;
import android.util.Base64;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

public class DesktopTcpBridge {
    private static final String MASTER_SECRET = "AskeriHavacilikKriptoMesh2026!#UltraGuvenlik";
    private static final String SALT_LABEL = "AskeriTelsiz_AES256GCM_PBKDF2_Salt_2026";
    private static final int PBKDF2_ITERATIONS = 200000;
    private static final int NONCE_LEN = 12;
    private static final int MAX_HEADER_BYTES = 1024;
    private static final int MAX_PACKET_BYTES = 16 * 1024 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private final Activity activity;
    private final WebView webView;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();
    private final Object sendLock = new Object();

    private volatile boolean active = false;
    private volatile boolean switching = false;
    private volatile Socket socket;
    private volatile OutputStream outStream;
    private volatile SecretKeySpec aesKey;
    private volatile String fingerprint = "";
    private volatile String deviceName = "A7-Pilot";
    private volatile String currentHost = "";
    private volatile int currentPort = 9999;
    private volatile String roomPassword = "";
    private volatile int sessionGen = 0;
    private ScheduledExecutorService pingPool;

    public DesktopTcpBridge(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    public boolean isConnected() {
        Socket s = socket;
        return active && s != null && s.isConnected() && !s.isClosed();
    }

    public void connect(final String host, final int port, final String name, final String pass) {
        disconnect();
        final int gen = ++sessionGen;
        active = true;
        currentHost = host == null ? "" : host.trim();
        currentPort = (port > 0 && port <= 65535) ? port : 9999;
        deviceName = sanitizeName(name);
        roomPassword = pass == null ? "" : pass.trim();

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    emitState("status", "Anahtar turetiliyor (AES-256-GCM)...");
                    byte[] keyBytes = deriveKey(roomPassword);
                    if (gen != sessionGen || !active) return;
                    aesKey = new SecretKeySpec(keyBytes, "AES");
                    fingerprint = sha256HexPrefix(keyBytes, 6);

                    emitState("status", "PC sunucusuna baglaniliyor: " + currentHost + ":" + currentPort);
                    openSocketAndLoop(currentHost, currentPort, gen);
                } catch (Exception e) {
                    if (gen == sessionGen) {
                        active = false;
                        emitError("Baglanti hatasi: " + safeMsg(e));
                    }
                }
            }
        }, "DesktopTcpConnect");
        t.start();
    }

    private void openSocketAndLoop(final String host, final int port, final int gen) throws Exception {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 10000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(0);

        if (gen != sessionGen || !active) {
            try { s.close(); } catch (Exception ignored) {}
            return;
        }

        OutputStream os = s.getOutputStream();
        InputStream is = s.getInputStream();
        synchronized (sendLock) {
            socket = s;
            outStream = os;
        }

        sendRawPacket("KIMLIK", "SANTRAL", deviceName, "", ("KIMLIK|" + deviceName).getBytes(UTF8));
        startPingLoop(gen);

        JSONObject ev = new JSONObject();
        ev.put("type", "connected");
        ev.put("host", host);
        ev.put("port", port);
        ev.put("name", deviceName);
        ev.put("fingerprint", fingerprint);
        emitJson(ev);

        readLoop(s, is, gen);
    }

    private void startPingLoop(final int gen) {
        stopPingLoop();
        pingPool = Executors.newSingleThreadScheduledExecutor();
        pingPool.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (gen != sessionGen || !active || !isConnected()) return;
                try {
                    String ts = String.format(Locale.US, "%.3f", System.currentTimeMillis() / 1000.0);
                    sendRawPacket("PING", "SANTRAL", deviceName, "", ts.getBytes(UTF8));
                } catch (Exception ignored) {}
            }
        }, 2, 5, TimeUnit.SECONDS);
    }

    private void stopPingLoop() {
        ScheduledExecutorService p = pingPool;
        pingPool = null;
        if (p != null) {
            try { p.shutdownNow(); } catch (Exception ignored) {}
        }
    }

    public void disconnect() {
        active = false;
        sessionGen++;
        stopPingLoop();
        closeSocketOnly();
        emitSimple("disconnected");
    }

    private void closeSocketOnly() {
        Socket old;
        synchronized (sendLock) {
            old = socket;
            socket = null;
            outStream = null;
        }
        if (old != null) {
            try { old.shutdownInput(); } catch (Exception ignored) {}
            try { old.shutdownOutput(); } catch (Exception ignored) {}
            try { old.close(); } catch (Exception ignored) {}
        }
    }

    public void sendFromJs(final String type, final String target, final String extra, final String dataB64, final boolean isUtf8) {
        if (!active || !isConnected()) return;
        ioPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] payload;
                    if ("SES".equals(type)) {
                        byte[] i16 = Base64.decode(dataB64 == null ? "" : dataB64, Base64.DEFAULT);
                        payload = int16LeToFloat32Le(i16);
                    } else if (isUtf8) {
                        payload = (dataB64 == null ? "" : dataB64).getBytes(UTF8);
                    } else {
                        payload = Base64.decode(dataB64 == null ? "" : dataB64, Base64.DEFAULT);
                    }
                    String dst = (target == null || target.trim().isEmpty()) ? "HERKES" : target.trim();
                    sendRawPacket(type, dst, deviceName, extra == null ? "" : extra, payload);
                } catch (Exception ignored) {}
            }
        });
    }

    private void sendRawPacket(String tip, String hedef, String kaynak, String ek, byte[] plain) throws Exception {
        SecretKeySpec key = aesKey;
        if (key == null) return;
        byte[] nonce = new byte[NONCE_LEN];
        random.nextBytes(nonce);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
        byte[] ct = cipher.doFinal(plain == null ? new byte[0] : plain);

        byte[] combined = new byte[NONCE_LEN + ct.length];
        System.arraycopy(nonce, 0, combined, 0, NONCE_LEN);
        System.arraycopy(ct, 0, combined, NONCE_LEN, ct.length);

        byte[] b64 = Base64.encode(combined, Base64.NO_WRAP);
        if (b64.length > MAX_PACKET_BYTES) {
            throw new IllegalArgumentException("Paket boyutu siniri asti");
        }
        String cleanEk = (ek == null ? "" : ek).replace(":", "_").replace("|", "_");
        String headerStr = tip + "|" + hedef + "|" + kaynak + "|" + cleanEk + "|" + b64.length + ":";
        byte[] header = headerStr.getBytes(UTF8);

        synchronized (sendLock) {
            OutputStream os = outStream;
            if (os == null) return;
            os.write(header);
            os.write(b64);
            os.flush();
        }
    }

    private byte[] decryptPacket(byte[] b64Bytes) {
        try {
            SecretKeySpec key = aesKey;
            if (key == null) return null;
            byte[] combined = Base64.decode(b64Bytes, Base64.DEFAULT);
            if (combined == null || combined.length < NONCE_LEN + 16) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, combined, 0, NONCE_LEN));
            return cipher.doFinal(combined, NONCE_LEN, combined.length - NONCE_LEN);
        } catch (Exception e) {
            return null;
        }
    }

    private void readLoop(Socket mySocket, InputStream is, int gen) {
        byte[] chunk = new byte[16384];
        byte[] buf = new byte[65536];
        int bufLen = 0;

        try {
            while (active && gen == sessionGen && socket == mySocket) {
                int n = is.read(chunk);
                if (n <= 0) break;

                if (bufLen + n > MAX_PACKET_BYTES + MAX_HEADER_BYTES) {
                    bufLen = 0;
                    continue;
                }
                if (bufLen + n > buf.length) {
                    int nextSize = Math.max(buf.length * 2, bufLen + n);
                    buf = Arrays.copyOf(buf, nextSize);
                }
                System.arraycopy(chunk, 0, buf, bufLen, n);
                bufLen += n;

                while (true) {
                    int colon = indexOf(buf, bufLen, (byte) ':');
                    if (colon < 0) {
                        if (bufLen > MAX_HEADER_BYTES) bufLen = 0;
                        break;
                    }
                    if (colon > MAX_HEADER_BYTES) {
                        bufLen = shiftLeft(buf, bufLen, colon + 1);
                        continue;
                    }
                    String header = new String(buf, 0, colon, UTF8);
                    String[] parts = header.split("\\|", -1);
                    if (parts.length < 5) {
                        bufLen = shiftLeft(buf, bufLen, colon + 1);
                        continue;
                    }
                    int payloadLen;
                    try {
                        payloadLen = Integer.parseInt(parts[parts.length - 1]);
                    } catch (NumberFormatException ex) {
                        bufLen = shiftLeft(buf, bufLen, colon + 1);
                        continue;
                    }
                    if (payloadLen <= 0 || payloadLen > MAX_PACKET_BYTES) {
                        bufLen = shiftLeft(buf, bufLen, colon + 1);
                        continue;
                    }
                    int totalEnd = colon + 1 + payloadLen;
                    if (bufLen < totalEnd) break;

                    String tip = parts[0];
                    String hedef = parts[1];
                    String kaynak = parts[2];
                    StringBuilder ekSb = new StringBuilder();
                    for (int i = 3; i < parts.length - 1; i++) {
                        if (i > 3) ekSb.append('|');
                        ekSb.append(parts[i]);
                    }
                    String ek = ekSb.toString();

                    byte[] b64Slice = new byte[payloadLen];
                    System.arraycopy(buf, colon + 1, b64Slice, 0, payloadLen);
                    bufLen = shiftLeft(buf, bufLen, totalEnd);

                    byte[] plain = decryptPacket(b64Slice);
                    if (plain == null) {
                        if ("KIMLIK_ONAY".equals(tip)) {
                            emitError("Oda parolasi uyusmuyor (AES-256-GCM dogrulamasi basarisiz).");
                        }
                        continue;
                    }
                    handlePacket(tip, hedef, kaynak, ek, plain, gen);
                }
            }
        } catch (Exception e) {
            if (active && gen == sessionGen && !switching && socket == mySocket) {
                emitError("Baglanti koptu: " + safeMsg(e));
            }
        } finally {
            if (active && gen == sessionGen && !switching && socket == mySocket) {
                active = false;
                stopPingLoop();
                closeSocketOnly();
                emitSimple("disconnected");
            }
        }
    }

    private void handlePacket(String tip, String hedef, String kaynak, String ek, byte[] plain, final int gen) {
        try {
            if ("KIMLIK_ONAY".equals(tip)) {
                JSONObject info = new JSONObject(new String(plain, UTF8));
                String assigned = info.optString("atanan", "").trim();
                boolean conflict = info.optBoolean("cakisma", false);
                if (!assigned.isEmpty()) deviceName = assigned;
                JSONObject ev = new JSONObject();
                ev.put("type", "identity");
                ev.put("name", deviceName);
                ev.put("conflict", conflict);
                emitJson(ev);
            } else if ("PONG".equals(tip)) {
                double t0 = Double.parseDouble(new String(plain, UTF8).trim());
                long ms = Math.max(1L, Math.round((System.currentTimeMillis() / 1000.0 - t0) * 1000.0));
                JSONObject ev = new JSONObject();
                ev.put("type", "ping");
                ev.put("ms", ms);
                emitJson(ev);
            } else if ("SES".equals(tip)) {
                if (!deviceName.equals(kaynak) && ("HERKES".equals(hedef) || deviceName.equals(hedef))) {
                    byte[] pcm16 = float32LeToInt16Le(plain);
                    if (pcm16.length > 0) {
                        JSONObject ev = new JSONObject();
                        ev.put("type", "audio");
                        ev.put("sender", kaynak);
                        ev.put("channel", ek);
                        ev.put("sampleRate", 16000);
                        ev.put("data", Base64.encodeToString(pcm16, Base64.NO_WRAP));
                        emitJson(ev);
                    }
                }
            } else if ("YAZI".equals(tip) || "OZEL_YAZI".equals(tip)) {
                if (!deviceName.equals(kaynak)) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "OZEL_YAZI".equals(tip) ? "private_chat" : "chat");
                    ev.put("sender", kaynak);
                    ev.put("channel", ek);
                    ev.put("text", new String(plain, UTF8));
                    emitJson(ev);
                }
            } else if ("TELSIZ_DURUM".equals(tip)) {
                JSONObject ev = new JSONObject();
                ev.put("type", "talk_end");
                ev.put("sender", kaynak);
                emitJson(ev);
            } else if ("PILOT_DURUM".equals(tip)) {
                if (!deviceName.equals(kaynak)) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "peer_status");
                    ev.put("sender", kaynak);
                    ev.put("status", new String(plain, UTF8).trim());
                    emitJson(ev);
                }
            } else if ("DOSYA".equals(tip)) {
                if (plain.length <= 5 * 1024 * 1024 + 1024) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "file");
                    ev.put("sender", kaynak);
                    ev.put("name", ek.isEmpty() ? "dosya.bin" : ek);
                    ev.put("size", plain.length);
                    ev.put("data", "data:application/octet-stream;base64," + Base64.encodeToString(plain, Base64.NO_WRAP));
                    emitJson(ev);
                }
            } else if ("KAMERA_KARE".equals(tip) || "EKRAN_KARE".equals(tip)) {
                if (plain.length > 0 && plain.length <= 2 * 1024 * 1024) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "video_frame");
                    ev.put("sender", kaynak + ("EKRAN_KARE".equals(tip) ? " (Ekran)" : " (Kamera)"));
                    ev.put("data", "data:image/jpeg;base64," + Base64.encodeToString(plain, Base64.NO_WRAP));
                    emitJson(ev);
                }
            } else if ("KAMERA_DURUM".equals(tip) || "EKRAN_DURUM".equals(tip)) {
                String txt = new String(plain, UTF8).trim();
                if ("DURDU".equals(txt)) {
                    emitSimple("video_stop");
                }
            } else if ("TUNEL_GUNCELLE".equals(tip)) {
                final String nextAddr = new String(plain, UTF8).trim();
                if (!nextAddr.isEmpty()) {
                    handleTunnelSwitch(nextAddr, gen);
                }
            }
        } catch (Exception ignored) {}
    }

    private void handleTunnelSwitch(final String nextAddr, final int gen) {
        if (switching || gen != sessionGen || !active) return;
        switching = true;
        Thread sw = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String clean = nextAddr.replace("tcp://", "").replace("http://", "").replace("https://", "").trim();
                    int slash = clean.indexOf('/');
                    if (slash >= 0) clean = clean.substring(0, slash);
                    String host = clean;
                    int port = 9999;
                    int colon = clean.lastIndexOf(':');
                    if (colon > 0) {
                        host = clean.substring(0, colon);
                        try { port = Integer.parseInt(clean.substring(colon + 1)); } catch (Exception ignored) {}
                    }
                    // Close old socket FIRST so Windows host does not rename us to _2 / _3
                    stopPingLoop();
                    closeSocketOnly();
                    Thread.sleep(250);
                    if (gen != sessionGen || !active) return;
                    currentHost = host;
                    currentPort = port;
                    switching = false;
                    JSONObject ev = new JSONObject();
                    ev.put("type", "tunnel_switch");
                    ev.put("address", host + ":" + port);
                    emitJson(ev);
                    openSocketAndLoop(host, port, gen);
                } catch (Exception e) {
                    switching = false;
                    if (gen == sessionGen && active) {
                        active = false;
                        emitError("22 dk tunel gecisi basarisiz: " + safeMsg(e));
                        emitSimple("disconnected");
                    }
                }
            }
        }, "DesktopTcpHandover");
        sw.start();
    }

    private static byte[] int16LeToFloat32Le(byte[] i16) {
        int samples = i16.length / 2;
        ByteBuffer in = ByteBuffer.wrap(i16).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) {
            out.putFloat(in.getShort() / 32768.0f);
        }
        return out.array();
    }

    private static byte[] float32LeToInt16Le(byte[] f32) {
        int samples = f32.length / 4;
        ByteBuffer in = ByteBuffer.wrap(f32).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) {
            float v = in.getFloat();
            if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            out.putShort((short) (v < 0 ? v * 32768f : v * 32767f));
        }
        return out.array();
    }

    private static byte[] deriveKey(String password) throws Exception {
        byte[] salt = MessageDigest.getInstance("SHA-256").digest(SALT_LABEL.getBytes(UTF8));
        byte[] raw = (MASTER_SECRET + "::" + password).getBytes(UTF8);

        if (Build.VERSION.SDK_INT >= 26) {
            try {
                // Note: PBEKeySpec uses char[], which loses non-ASCII byte equivalence if UTF-8 bytes are passed,
                // so use pure HMAC-SHA256 PBKDF2 whenever password contains non-ASCII or always for exact match.
                boolean asciiOnly = true;
                for (byte b : raw) {
                    if ((b & 0x80) != 0) { asciiOnly = false; break; }
                }
                if (asciiOnly) {
                    char[] chars = new char[raw.length];
                    for (int i = 0; i < raw.length; i++) chars[i] = (char) raw[i];
                    PBEKeySpec spec = new PBEKeySpec(chars, salt, PBKDF2_ITERATIONS, 256);
                    SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                    return skf.generateSecret(spec).getEncoded();
                }
            } catch (Exception ignored) {
                // Fall back to pure-Java RFC 2898 PBKDF2-HMAC-SHA256
            }
        }
        return pbkdf2HmacSha256(raw, salt, PBKDF2_ITERATIONS, 32);
    }

    private static byte[] pbkdf2HmacSha256(byte[] password, byte[] salt, int iterations, int dkLen) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(password, "HmacSHA256"));
        int hLen = 32;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] dk = new byte[blocks * hLen];
        byte[] u = new byte[hLen];
        byte[] t = new byte[hLen];
        byte[] saltBlock = new byte[salt.length + 4];
        System.arraycopy(salt, 0, saltBlock, 0, salt.length);

        for (int b = 1; b <= blocks; b++) {
            saltBlock[salt.length] = (byte) (b >>> 24);
            saltBlock[salt.length + 1] = (byte) (b >>> 16);
            saltBlock[salt.length + 2] = (byte) (b >>> 8);
            saltBlock[salt.length + 3] = (byte) b;
            byte[] first = mac.doFinal(saltBlock);
            System.arraycopy(first, 0, u, 0, hLen);
            System.arraycopy(first, 0, t, 0, hLen);
            for (int c = 1; c < iterations; c++) {
                u = mac.doFinal(u);
                for (int k = 0; k < hLen; k++) t[k] ^= u[k];
            }
            System.arraycopy(t, 0, dk, (b - 1) * hLen, hLen);
        }
        return Arrays.copyOf(dk, dkLen);
    }

    private static String sha256HexPrefix(byte[] bytes, int numBytes) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(numBytes, d.length); i++) {
            sb.append(String.format(Locale.US, "%02X", d[i] & 0xFF));
        }
        return sb.toString();
    }

    private static int indexOf(byte[] arr, int len, byte target) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == target) return i;
        }
        return -1;
    }

    private static int shiftLeft(byte[] arr, int len, int start) {
        int rem = len - start;
        if (rem > 0) System.arraycopy(arr, start, arr, 0, rem);
        return Math.max(0, rem);
    }

    private static String sanitizeName(String raw) {
        String s = (raw == null ? "A7-Pilot" : raw).trim().replaceAll("[|:\\r\\n\\t\\\\/]", "_");
        if (s.isEmpty()) s = "A7-Pilot";
        if (s.length() > 24) s = s.substring(0, 24);
        return s;
    }

    private static String safeMsg(Exception e) {
        String m = e == null ? "" : e.getMessage();
        return (m == null || m.trim().isEmpty()) ? (e == null ? "Hata" : e.getClass().getSimpleName()) : m;
    }

    private void emitSimple(String type) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            emitJson(ev);
        } catch (Exception ignored) {}
    }

    private void emitState(String type, String msg) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", type);
            ev.put("message", msg);
            emitJson(ev);
        } catch (Exception ignored) {}
    }

    private void emitError(String msg) {
        emitState("error", msg);
    }

    private void emitJson(final JSONObject ev) {
        final String js = "if(window.__onDesktopEvent){window.__onDesktopEvent(" + ev.toString() + ");}";
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView == null) return;
                if (Build.VERSION.SDK_INT >= 19) {
                    webView.evaluateJavascript(js, null);
                } else {
                    webView.loadUrl("javascript:" + js);
                }
            }
        });
    }
}
