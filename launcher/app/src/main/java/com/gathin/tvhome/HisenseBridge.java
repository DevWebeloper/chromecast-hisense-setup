package com.gathin.tvhome;

import android.content.Context;
import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Takes over the Hisense TV's built-in app buttons (Netflix and the like) for the Chromecast. A VIDAA TV gives no
 * way to remap them and never passes them over HDMI-CEC, but its local MQTT remote API (port 36669, the one the
 * official phone remote uses) switches inputs, and its DIAL server (port 3367) says which app is running. When a
 * mapped app starts, this bridge closes it, switches the TV back to the Chromecast's HDMI port and opens the mapped
 * app here. Runs inside InputKeyService, so it is always up and may start activities.
 * Config: hisense_host (empty = off, "auto" = find it), hisense_hdmi, hisense_app_map in config.xml.
 * The TV's address is not fixed (DHCP hands it a new one after a power cut), so when it stops answering the bridge
 * looks for port 36669 on this device's own subnet and remembers what it found.
 */
final class HisenseBridge implements Runnable {
    private static final String TAG = "HisenseBridge";
    // Paired with the TV once by PIN (vidaa-control/hisense.py pair); the TV remembers this uuid.
    private static final String CLIENT_ID = "c1:a0:de:5c:00:01$his$FF3B27_vidaacommon_001";
    private static final String TOPIC_PICTURE = "/remoteapp/mobile/broadcast/platform_service/data/picturesetting";

    private static final String PREFS = "hisense_bridge", PREF_HOST = "host";
    private static final long SCAN_INTERVAL_MS = 60_000;

    private final Context ctx;
    private final String hdmi;
    /** The TV's current address; null until found. */
    private volatile String host;
    private long lastScan;
    private final String[] dialNames, targets;
    private final boolean[] wasRunning;
    private volatile boolean running = true;
    private volatile OutputStream out;
    private volatile long fastPollUntil;
    private int dialErrors;
    // An app the TV opened that DIAL cannot name (Shahid VIP's button): it reports menu 6 = 13 but, unlike
    // Netflix, Prime Video and VIDAA's own home, leaves menu 27 alone. Seen alone for a while, it means "home".
    private static final Pattern MENU = Pattern.compile("\"menu_id\":(\\d+).*?\"menu_value\":(-?\\d+)");
    private volatile long unnamedAppSince;
    private volatile boolean sawMenu27;
    private volatile long lastRedirect;
    // The input the TV last reported ("HDMI1", "HDMI2", "TV"); null until it says. Ends in ".../ui_service/state".
    private static final String TOPIC_STATE_END = "/ui_service/state";
    private static final Pattern STATE_SOURCE = Pattern.compile("\"statetype\":\"sourceswitch\"");
    private static final Pattern SOURCE_ID = Pattern.compile("\"sourceid\":\"([^\"]+)\"");
    private volatile String tvSource;

    /** appMap entries: "DialName=package", e.g. Netflix=com.stremio.one, AmazonInstantVideo=...youtube.tv */
    HisenseBridge(Context ctx, String host, String hdmi, String[] appMap) {
        this.ctx = ctx.getApplicationContext();
        String saved = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_HOST, null);
        this.host = "auto".equalsIgnoreCase(host) ? saved : host;
        this.hdmi = hdmi;
        dialNames = new String[appMap.length];
        targets = new String[appMap.length];
        for (int i = 0; i < appMap.length; i++) {
            String[] kv = appMap[i].split("=", 2);
            dialNames[i] = kv[0].trim();
            targets[i] = kv.length > 1 ? kv[1].trim() : "";
        }
        wasRunning = new boolean[appMap.length];
    }

    void start() {
        Thread t = new Thread(this, TAG);
        t.setDaemon(true);
        t.start();
        Thread d = new Thread(this::dialLoop, TAG + "-dial");
        d.setDaemon(true);
        d.start();
    }

    /**
     * The TV's DIAL server (port 3367) says by name whether Netflix or Prime Video is running, which the MQTT
     * picture broadcasts cannot: they look the same for every app and for VIDAA's own home. Poll it twice a second,
     * and every 150 ms for a few seconds after a picture change, so a remote button is caught at once.
     */
    private void dialLoop() {
        while (running) {
            for (int i = 0; i < dialNames.length; i++) {
                String state = dialState(dialNames[i]);
                if (state == null) continue;
                dialErrors = 0;
                boolean now = "running".equals(state);
                if (now && !wasRunning[i]) redirect(i);
                wasRunning[i] = now;
            }
            long since = unnamedAppSince;
            if (since > 0 && System.currentTimeMillis() - since > 2_500) {
                unnamedAppSince = 0;
                String source = tvSource;
                if (source != null && !source.equalsIgnoreCase(hdmi)) {
                    // On another input (a PC on HDMI1): a source that loses its signal, as a PC does when it
                    // restarts, reads the same as the Shahid button. Leave the TV where the person put it.
                    if (!sawMenu27) Log.i(TAG, "unnamed app while on " + source + ": staying there");
                } else if (!sawMenu27 && lastRedirect < since) {
                    goHome();
                }
            }
            sleep(System.currentTimeMillis() < fastPollUntil ? 150 : 500);
        }
    }

    private void goHome() {
        Log.i(TAG, "TV opened an unnamed app (Shahid button): back to " + hdmi + ", Chromecast home");
        try {
            ctx.startActivity(new android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_HOME)
                    .setPackage(ctx.getPackageName())
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.w(TAG, "home: " + e);
        }
        switchToHdmi();
    }

    private void switchToHdmi() {
        tvSource = hdmi;
        try {
            publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/changesource", "{\"sourceid\":\"" + hdmi + "\"}");
        } catch (IOException e) {
            Log.w(TAG, "changesource: " + e);
        }
    }

    private void redirect(int i) {
        lastRedirect = System.currentTimeMillis();
        Log.i(TAG, dialNames[i] + " started on the TV: back to " + hdmi + ", opening " + targets[i]);
        // Start the app first: it is up by the time the TV has finished switching inputs.
        RemoteKeys.launch(ctx, targets[i]);
        switchToHdmi();
        dialStop(dialNames[i]);   // close the TV's copy so it does not keep running behind HDMI
    }

    private String dialState(String name) {
        String h = host;
        if (h == null) return null;
        try {
            String xml = http(h, "GET", "/apps/" + name, 800);
            Matcher m = Pattern.compile("<state>(\\w+)</state>").matcher(xml);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            // The DIAL server is briefly busy while an app starts; log only lasting trouble.
            if (++dialErrors % 20 == 1) Log.w(TAG, "dial " + name + ": " + e);
            return null;
        }
    }

    private void dialStop(String name) {
        String h = host;
        if (h == null) return;
        try {
            http(h, "DELETE", "/apps/" + name + "/run", 1500);
        } catch (Exception e) {
            Log.w(TAG, "dial stop " + name + ": " + e);
        }
    }

    /**
     * One plain HTTP/1.0 request to the DIAL server. A bare socket, not HttpURLConnection: Android's cleartext
     * policy can only allow plain HTTP per fixed address, and the TV's address changes.
     */
    private static String http(String h, String method, String path, int timeoutMs) throws IOException {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(h, 3367), 800);
            s.setSoTimeout(timeoutMs);
            OutputStream o = s.getOutputStream();
            o.write((method + " " + path + " HTTP/1.0\r\nHost: " + h + ":3367\r\nContent-Length: 0\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            o.flush();
            String r = new String(readAll(s.getInputStream()), StandardCharsets.UTF_8);
            if (!r.startsWith("HTTP/1.")) throw new IOException("not HTTP");
            int body = r.indexOf("\r\n\r\n");
            return body < 0 ? "" : r.substring(body + 4);
        }
    }

    /**
     * Looks for the TV's MQTT port on every address of this device's IPv4 subnet(s), a few dozen at a time.
     * Returns the first address that also runs the DIAL server, else the first with the MQTT port, else null.
     */
    private static String discover() {
        java.util.List<String> candidates = new java.util.ArrayList<>();
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    java.net.InetAddress a = ia.getAddress();
                    if (!(a instanceof java.net.Inet4Address) || !a.isSiteLocalAddress()) continue;
                    byte[] b = a.getAddress();
                    String prefix = (b[0] & 0xff) + "." + (b[1] & 0xff) + "." + (b[2] & 0xff) + ".";
                    for (int i = 1; i < 255; i++) {
                        if (i == (b[3] & 0xff)) continue;
                        String c = prefix + i;
                        if (!candidates.contains(c)) candidates.add(c);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "interfaces: " + e);
        }
        if (candidates.isEmpty()) return null;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(48);
        try {
            java.util.List<java.util.concurrent.Future<Boolean>> open = new java.util.ArrayList<>();
            for (String c : candidates) open.add(pool.submit(() -> portOpen(c, 36669)));
            String fallback = null;
            for (int i = 0; i < candidates.size(); i++) {
                if (!Boolean.TRUE.equals(open.get(i).get())) continue;
                String c = candidates.get(i);
                if (portOpen(c, 3367)) return c;
                if (fallback == null) fallback = c;
            }
            return fallback;
        } catch (Exception e) {
            Log.w(TAG, "scan: " + e);
            return null;
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean portOpen(String h, int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(h, port), 400);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Scans for the TV at most once a minute (it may simply be off); true when it found a new address. */
    private boolean rediscover() {
        long now = System.currentTimeMillis();
        if (now - lastScan < SCAN_INTERVAL_MS) return false;
        lastScan = now;
        String found = discover();
        Log.i(TAG, "scan: " + (found == null ? "no TV found" : "TV at " + found));
        if (found == null || found.equals(host)) return false;
        host = found;
        return true;
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        for (int n; (n = is.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    void stop() {
        running = false;
        OutputStream o = out;
        if (o != null) try {
            o.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void run() {
        while (running) {
            String h = host;
            if (h == null) {
                if (!rediscover()) sleep(10_000);
                continue;
            }
            try (SSLSocket s = (SSLSocket) tls().getSocketFactory().createSocket()) {
                s.connect(new java.net.InetSocketAddress(h, 36669), 3_000);
                s.setSoTimeout(45_000);
                s.startHandshake();
                out = s.getOutputStream();
                DataInputStream in = new DataInputStream(s.getInputStream());
                send(connectPacket());
                if ((in.readUnsignedByte() >> 4) != 2) throw new IOException("no CONNACK");
                byte[] ack = read(in);
                if (ack.length < 2 || ack[1] != 0) throw new IOException("refused " + (ack.length > 1 ? ack[1] : -1));
                send(subscribePacket("/remoteapp/mobile/#"));
                // Ask which input is on now; the answer comes back as a state message (onPublish).
                publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/gettvstate", "");
                Log.i(TAG, "connected to " + h);
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_HOST, h).apply();
                long lastPing = System.currentTimeMillis();
                while (running) {
                    if (System.currentTimeMillis() - lastPing > 25_000) {
                        send(new byte[]{(byte) 0xC0, 0});
                        lastPing = System.currentTimeMillis();
                    }
                    int head;
                    try {
                        head = in.readUnsignedByte();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    byte[] body = read(in);
                    if ((head >> 4) == 3) onPublish(head, body);
                }
            } catch (Exception e) {
                Log.w(TAG, "connection: " + e);
            }
            out = null;
            // TV off, rebooting or at a new address: look for it, else try again later.
            if (running && !rediscover()) sleep(10_000);
        }
    }

    /**
     * The input in a TV state message ({"statetype":"sourceswitch","sourceid":"HDMI1",...}), or null when the
     * message is about something else (an app, standby).
     */
    static String sourceOf(String state) {
        if (state == null || !STATE_SOURCE.matcher(state).find()) return null;
        Matcher m = SOURCE_ID.matcher(state);
        return m.find() ? m.group(1) : null;
    }

    private void onPublish(int head, byte[] b) {
        int tlen = ((b[0] & 0xff) << 8) | (b[1] & 0xff);
        String topic = new String(b, 2, tlen, StandardCharsets.UTF_8);
        boolean picture = TOPIC_PICTURE.equals(topic);
        if (!picture && !topic.endsWith(TOPIC_STATE_END)) return;
        String payload = new String(b, 2 + tlen + (((head >> 1) & 3) > 0 ? 2 : 0),
                b.length - 2 - tlen - (((head >> 1) & 3) > 0 ? 2 : 0), StandardCharsets.UTF_8).replaceAll("\\s+", "");
        if (!picture) {
            String source = sourceOf(payload);
            if (source != null) tvSource = source;
            return;
        }
        // Any picture change (a new app or input) means: look at DIAL closely for the next few seconds.
        fastPollUntil = System.currentTimeMillis() + 4_000;
        Matcher m = MENU.matcher(payload);
        if (!m.find()) return;
        if ("6".equals(m.group(1))) {
            if ("13".equals(m.group(2))) {
                unnamedAppSince = System.currentTimeMillis();
                sawMenu27 = false;
            } else {
                unnamedAppSince = 0;   // back on an HDMI input
            }
        } else if ("27".equals(m.group(1)) && "1".equals(m.group(2))) {
            sawMenu27 = true;
        }
    }

    /**
     * Presses one of the TV remote's keys on the TV itself (KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_MUTE), so a game
     * controller changes the TV's volume rather than the Chromecast's own output level. Sent off the caller's
     * (main) thread. False when there is no connection to the TV, for the caller to fall back.
     */
    boolean sendKey(String key) {
        if (out == null) return false;
        new Thread(() -> {
            try {
                publish("/remoteapp/tv/remote_service/" + CLIENT_ID + "/actions/sendkey", key);
            } catch (IOException e) {
                Log.w(TAG, "sendkey " + key + ": " + e);
            }
        }, "hisense-key").start();
        return true;
    }

    /** Switches the TV to one of its inputs ("HDMI1", "HDMI2", "TV"); false when there is no connection. */
    boolean changeSource(String sourceId) {
        if (out == null) return false;
        tvSource = sourceId;   // the TV's own state message confirms it a moment later
        new Thread(() -> {
            try {
                publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/changesource",
                        "{\"sourceid\":\"" + sourceId.replace("\"", "") + "\"}");
            } catch (IOException e) {
                Log.w(TAG, "changesource " + sourceId + ": " + e);
            }
        }, "hisense-source").start();
        return true;
    }

    // --- minimal MQTT 3.1.1 (QoS 0 only) ---

    private synchronized void send(byte[] p) throws IOException {
        OutputStream o = out;
        if (o == null) throw new IOException("not connected");
        o.write(p);
        o.flush();
    }

    private void publish(String topic, String payload) throws IOException {
        ByteArrayOutputStream v = new ByteArrayOutputStream();
        str(v, topic);
        byte[] pl = payload.getBytes(StandardCharsets.UTF_8);
        v.write(pl, 0, pl.length);
        send(packet(0x30, v.toByteArray()));
    }

    private static byte[] connectPacket() {
        ByteArrayOutputStream v = new ByteArrayOutputStream();
        str(v, "MQTT");
        v.write(4);          // protocol level 3.1.1
        v.write(0xC2);       // username, password, clean session
        v.write(0);
        v.write(60);         // keep alive, seconds
        str(v, CLIENT_ID);
        str(v, "hisenseservice");
        str(v, "multimqttservice");
        return packet(0x10, v.toByteArray());
    }

    private static byte[] subscribePacket(String topic) {
        ByteArrayOutputStream v = new ByteArrayOutputStream();
        v.write(0);
        v.write(1);          // packet id
        str(v, topic);
        v.write(0);          // QoS 0
        return packet(0x82, v.toByteArray());
    }

    private static void str(ByteArrayOutputStream v, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        v.write(b.length >> 8);
        v.write(b.length & 0xff);
        v.write(b, 0, b.length);
    }

    private static byte[] packet(int type, byte[] body) {
        ByteArrayOutputStream p = new ByteArrayOutputStream();
        p.write(type);
        int len = body.length;
        do {
            int d = len % 128;
            len /= 128;
            p.write(len > 0 ? d | 0x80 : d);
        } while (len > 0);
        p.write(body, 0, body.length);
        return p.toByteArray();
    }

    private static byte[] read(DataInputStream in) throws IOException {
        int len = 0, mul = 1, d;
        do {
            d = in.readUnsignedByte();
            len += (d & 0x7f) * mul;
            mul *= 128;
        } while ((d & 0x80) != 0);
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    // --- TLS with the VIDAA remote app's client certificate (res/raw) ---

    private SSLContext tls() throws Exception {
        X509Certificate cert;
        try (InputStream is = ctx.getResources().openRawResource(R.raw.hisense_client_cert)) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(is);
        }
        String pem;
        try (InputStream is = ctx.getResources().openRawResource(R.raw.hisense_client_key)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = is.read(buf)) > 0; ) b.write(buf, 0, n);
            pem = b.toString("UTF-8");
        }
        byte[] der = Base64.decode(pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""), Base64.DEFAULT);
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("client", key, new char[0], new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        // The TV's certificate is self-signed by Hisense's private RemoteCA and names 127.0.0.1; the official app
        // does not check it either. Only a host on the home network is ever dialled.
        TrustManager[] trustAll = {new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {
            }

            public void checkServerTrusted(X509Certificate[] c, String a) {
            }

            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext sc = SSLContext.getInstance("TLSv1.2");
        sc.init(kmf.getKeyManagers(), trustAll, null);
        return sc;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
