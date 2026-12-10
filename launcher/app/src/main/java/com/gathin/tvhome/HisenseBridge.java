package com.gathin.tvhome;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;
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
 * The TV also goes away without saying so (standby, a power cut, a restart). The bridge pings it, so a dead
 * connection is noticed in seconds; it then connects again by itself, at once when a button asks for the TV. A key
 * pressed meanwhile is not kept (sendKey says false and the caller falls back); an input change is, for a short
 * while (Link.PENDING_MS).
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
    /** Where commands are written; null whenever the TV has not (yet) accepted a connection. */
    private volatile OutputStream out;
    /** The connection behind `out`, also while it is still being set up, so stop() can close it. */
    private volatile java.net.Socket sock;
    private final Link link = new Link();
    private SSLContext tlsContext;
    private static final byte[] PINGREQ = {(byte) 0xC0, 0};
    /** Until the TV has accepted the connection, wait no longer than this for each answer (it may be starting up). */
    private static final int HELLO_MS = 10_000;
    /** How often the reader looks up from waiting for the TV, to send a ping or to see that one went unanswered. */
    private static final int TICK_MS = 3_000;
    /** A connection that lasted this long was a good one: the next loss starts again with the short waits. */
    private static final long STABLE_MS = 30_000;
    /** No real packet from the TV is anywhere near this; a larger length means the stream is garbled. */
    private static final int MAX_PACKET = 1 << 20;
    private final Object kickLock = new Object();
    private boolean kicked;
    private volatile boolean heardState;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable notSwitched = this::tellNotSwitched;
    private final Runnable trying = this::tellTrying;
    /** How long a button's input change may wait for the TV before the screen says so; a reconnect takes 1-2 s. */
    private static final long TRYING_MS = 2_000;
    /** Main thread only: when tellTrying last showed its message. */
    private long toldTryingAt;
    // One thread sends the keys and input changes, in the order they were pressed (a thread per press, as before,
    // could swap two volume steps). It ends itself when idle, and for good at stop().
    private final java.util.concurrent.ThreadPoolExecutor sender = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, "hisense-send");
                t.setDaemon(true);
                return t;
            });
    private volatile long fastPollUntil;
    private int dialErrors;
    // An app the TV opened that DIAL cannot name (Shahid VIP's button): it reports menu 6 = 13 but, unlike
    // Netflix, Prime Video and VIDAA's own home, leaves menu 27 alone. Seen alone for a while, it means "home".
    private static final Pattern MENU = Pattern.compile("\"menu_id\":(\\d+).*?\"menu_value\":(-?\\d+)");
    private volatile long unnamedAppSince;
    private volatile boolean sawMenu27;
    private volatile long lastRedirect;
    // The TV's last state message (topic ends in ".../ui_service/state") and when it came. The unnamed-app rule
    // asks afresh and trusts only an answer newer than the picture change: a remembered input goes stale when the
    // input changes another way (the TV's own remote, the PC's hisense.py), and a stale one sent a PC's switch to
    // SteamOS game mode (its HDMI signal blanks) to the Chromecast.
    private static final String TOPIC_STATE_END = "/ui_service/state";
    private static final Pattern STATE_SOURCE = Pattern.compile("\"statetype\":\"sourceswitch\"");
    private static final Pattern SOURCE_ID = Pattern.compile("\"sourceid\":\"([^\"]+)\"");
    private volatile String lastState;
    private volatile long stateAt;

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
        sender.allowCoreThreadTimeOut(true);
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
            try {
                dialPoll();
            } catch (RuntimeException e) {
                // One failed redirect (an app that cannot be started) must not end this thread: nothing would
                // watch the TV's app buttons any more, and nothing would say so.
                Log.w(TAG, "dial: " + e);
            }
            sleep(System.currentTimeMillis() < fastPollUntil ? 150 : 500);
        }
    }

    private void dialPoll() {
        for (int i = 0; i < dialNames.length; i++) {
            String state = dialState(dialNames[i]);
            if (state == null) continue;
            dialErrors = 0;
            boolean now = "running".equals(state);
            // Marked before the redirect, so a redirect that fails is not tried again twice a second.
            boolean started = now && !wasRunning[i];
            wasRunning[i] = now;
            if (started) redirect(i);
        }
        long since = unnamedAppSince;
        if (since > 0 && System.currentTimeMillis() - since > 2_500) {
            unnamedAppSince = 0;
            if (!sawMenu27 && lastRedirect < since) {
                String state = stateAt >= since ? lastState : null;
                if (unnamedAppMeansHome(state, hdmi)) {
                    goHome(state);
                } else {
                    // On another input (a PC on HDMI1): a source that loses its signal, as a PC does when it
                    // restarts or changes mode, reads the same as the Shahid button. Leave the TV where it is.
                    Log.i(TAG, "unnamed app, TV state " + shortState(state) + ": staying there");
                }
            }
        }
    }

    /**
     * Whether an unnamed app is the Shahid button, going by the TV's answer to a state question asked when it
     * appeared: the button opens an app ("statetype":"app"), or the TV is on this bridge's input. A PC's input that
     * loses its signal stays that input; standby is "fake_sleep_*". No answer (null): stay, because a PC's switch
     * must never end on the Chromecast. The cost: a Shahid press while the TV does not answer is not caught.
     */
    static boolean unnamedAppMeansHome(String state, String hdmi) {
        if (state == null) return false;
        if (state.contains("\"statetype\":\"app\"")) return true;
        String source = sourceOf(state);
        return source != null && source.equalsIgnoreCase(hdmi);
    }

    private static String shortState(String state) {
        if (state == null) return "(no fresh answer)";
        return state.length() > 120 ? state.substring(0, 120) + "..." : state;
    }

    /** Asks the TV for its state; the answer comes back as a state message (onPublish). */
    private void askState() {
        if (out == null) return;
        try {
            sender.execute(() -> {
                try {
                    publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/gettvstate", "");
                } catch (IOException e) {
                    Log.w(TAG, "gettvstate: " + e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // stop() came in between: no answer, so the unnamed app is left alone
        }
    }

    private void goHome(String state) {
        Log.i(TAG, "TV opened an unnamed app (Shahid button), TV state " + shortState(state) + ": back to " + hdmi
                + ", Chromecast home");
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
        // Sent on this (the DIAL) thread when the TV is connected, so it still goes out before the DIAL stop that
        // follows. Not connected (the TV's MQTT side can be down while DIAL answers): sent when it is back.
        if (wantSource(hdmi)) flushWanted();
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
        main.removeCallbacks(notSwitched);
        main.removeCallbacks(trying);
        sender.shutdownNow();
        kick();   // ends the reader's wait between two attempts
        java.net.Socket s = sock;
        // Not on the caller's (main) thread: closing a TLS connection writes a goodbye to the network, which
        // Android does not allow there. Closing it is what gets the reader thread out of its read.
        if (s != null) new Thread(() -> close(s), TAG + "-close").start();
    }

    private static void close(java.net.Socket s) {
        if (s != null) try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** Milliseconds that keep counting while the device sleeps, so a wait cannot look shorter than it was. */
    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    /**
     * How long to wait before connecting again after `failures` attempts or short-lived connections in a row.
     * Quick at first, since a TV that dropped the link is usually back at once; then no faster than every 10 s,
     * as before. A TV that refused this client is asked once a minute: only pairing changes its answer.
     */
    static long retryDelay(int failures, boolean refused) {
        if (refused) return 60_000;
        if (failures <= 1) return 1_000;
        if (failures == 2) return 2_000;
        return failures == 3 ? 5_000 : 10_000;
    }

    /** Why the TV said no in its CONNACK (the packet body), in words for the log; null when it said yes. */
    static String connackError(byte[] ack) {
        if (ack == null || ack.length < 2) return "broken CONNACK";
        if (ack[1] == 0) return null;
        if (ack[1] == 4 || ack[1] == 5) {
            return "the TV refused this remote (code " + ack[1] + "): it has to be paired again"
                    + " (vidaa-control/hisense.py pair)";
        }
        return "the TV refused the connection (code " + ack[1] + ")";
    }

    /** Waits `ms`, or only until a button asks for the TV (kick), but at least a second since the wait began. */
    private void pause(long ms) {
        long start = now(), end = start + ms;
        synchronized (kickLock) {
            while (running) {
                long left = (kicked ? Math.min(end, start + 1_000) : end) - now();
                if (left <= 0) break;
                try {
                    kickLock.wait(left);
                } catch (InterruptedException e) {
                    break;
                }
            }
            kicked = false;
        }
    }

    private void kick() {
        synchronized (kickLock) {
            kicked = true;
            kickLock.notifyAll();
        }
    }

    @Override
    public void run() {
        int failures = 0;
        while (running) {
            String h = host;
            if (h == null) {
                if (!rediscover()) pause(10_000);
                continue;
            }
            long up = 0;
            boolean refused = false;
            SSLSocket s = null;
            try {
                if (tlsContext == null) tlsContext = tls();   // once: it only reads the bundled certificate
                s = (SSLSocket) tlsContext.getSocketFactory().createSocket();
                sock = s;
                s.connect(new java.net.InetSocketAddress(h, 36669), 3_000);
                // A TV that is still starting up takes the connection and then says nothing: give up soon.
                s.setSoTimeout(HELLO_MS);
                s.startHandshake();
                OutputStream o = s.getOutputStream();
                DataInputStream in = new DataInputStream(s.getInputStream());
                // stop() may have come during the handshake. The bridge that replaces this one uses the same
                // client id, and the TV keeps one connection per id: saying hello now would throw the new one out.
                if (!running) break;
                o.write(connectPacket());
                o.flush();
                if ((in.readUnsignedByte() >> 4) != 2) throw new IOException("no CONNACK");
                String no = connackError(read(in));
                if (no != null) {
                    refused = true;
                    throw new IOException(no);
                }
                s.setSoTimeout(TICK_MS);
                link.connected(now());
                heardState = false;
                // Only now may keys go out (sendKey looks at `out`): the TV ignores what comes before its yes.
                out = o;
                send(subscribePacket("/remoteapp/mobile/#"));
                // Ask which input is on now; the answer comes back as a state message (onPublish).
                publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/gettvstate", "");
                if (link.probe(now(), true)) send(PINGREQ);   // learn at once whether this TV answers pings
                Log.i(TAG, "connected to " + h);
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_HOST, h).apply();
                up = now();
                flushWanted();   // an input change pressed while the TV was away
                boolean hinted = false;
                while (running) {
                    long t = now();
                    // A TV that went to standby or lost power does not close the connection: only its silence
                    // after a ping shows it, and without this check `out` would stay set and every key vanish.
                    String dead = link.dead(t);
                    if (dead != null) throw new IOException(dead);
                    if (link.pingDue(t)) send(PINGREQ);
                    if (!hinted && !heardState && t - up > 10_000) {
                        hinted = true;
                        Log.w(TAG, "connected, but the TV has not said which input is on: if keys do nothing, it may"
                                + " have to be paired again (vidaa-control/hisense.py pair)");
                    }
                    int head;
                    try {
                        head = in.readUnsignedByte();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    byte[] body = read(in);
                    if (link.inbound(now(), (head >> 4) == 13)) {
                        Log.i(TAG, "the TV answers pings: a dead connection is noticed within "
                                + (Link.PING_MS + Link.PROBE_MS + TICK_MS) / 1000 + " s");
                    }
                    if ((head >> 4) == 3) onPublish(head, body);
                }
            } catch (Exception e) {
                Log.w(TAG, "connection: " + e);
            } finally {
                out = null;
                sock = null;
                link.lost();
                close(s);
            }
            if (!running) break;
            failures = up > 0 && now() - up >= STABLE_MS ? 0 : failures + 1;
            // TV off, restarting or at a new address. The same address first (a dropped connection is usually
            // back at once); look for the TV elsewhere only when that failed twice.
            if (failures >= 2 && rediscover()) continue;
            pause(retryDelay(failures, refused));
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
            heardState = true;
            lastState = payload;
            stateAt = System.currentTimeMillis();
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
                askState();   // answered well inside the 2.5 s the rule waits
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
     * (main) thread. False when there is no connection to the TV, for the caller to fall back. A key is never
     * kept for later: a volume step that arrives seconds late is worse than none.
     */
    boolean sendKey(String key) {
        if (!running) return false;
        if (out == null) {
            kick();   // someone is at the TV: try it now, not at the end of the wait
            return false;
        }
        try {
            sender.execute(() -> {
                try {
                    publish("/remoteapp/tv/remote_service/" + CLIENT_ID + "/actions/sendkey", key);
                    // A dead connection still takes the bytes. A ping behind the key finds that out, so the next
                    // presses fall back instead of vanishing as well.
                    if (link.probe(now(), false)) send(PINGREQ);
                } catch (IOException e) {
                    Log.w(TAG, "sendkey " + key + ": " + e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false;   // stop() came in between
        }
        return true;
    }

    /**
     * Switches the TV to one of its inputs ("HDMI1", "HDMI2", "TV"). False when there is no connection right now;
     * the change is sent as soon as the TV is back if that is within Link.PENDING_MS. A message on screen says it
     * is being tried when that takes longer than TRYING_MS, and a second one says so when it was never sent.
     */
    boolean changeSource(String sourceId) {
        if (!wantSource(sourceId)) {
            // Only when the TV is still away after TRYING_MS: right after the Chromecast wakes the bridge is just
            // connecting again, and the change goes out a second or two later without a word. Posted, because the
            // caller can be the DIAL thread (a cast that maps to an action) and a toast needs the main one.
            if (running) main.postDelayed(trying, TRYING_MS);
            return false;
        }
        try {
            sender.execute(this::flushWanted);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false;   // stop() came in between
        }
        return true;
    }

    /** Notes the input to switch to (the newest wins); false when it has to wait for the TV to come back. */
    private boolean wantSource(String sourceId) {
        if (!running) return false;
        link.want(sourceId, now());
        main.removeCallbacks(notSwitched);
        main.postDelayed(notSwitched, Link.PENDING_MS + 500);
        if (out != null) return true;
        kick();
        return false;
    }

    /** Runs on the main thread when a button's input change still waits for the TV, so it does not look dead. */
    private void tellTrying() {
        long now = now();
        // Not once per press: a toast stays about 2 s, and the ones made meanwhile would queue up behind it.
        if (toldTryingAt != 0 && now - toldTryingAt < 3_000) return;
        toldTryingAt = now;
        try {
            Toast.makeText(ctx, R.string.tv_source_trying, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "toast: " + e);
        }
    }

    /** Sends the input change that is waiting, if there is one and the TV is connected. */
    private synchronized void flushWanted() {
        if (out == null) return;
        String s = link.toSend(now());
        if (s == null) return;
        try {
            publish("/remoteapp/tv/ui_service/" + CLIENT_ID + "/actions/changesource",
                    "{\"sourceid\":\"" + s.replace("\"", "") + "\"}");
            link.sent(s);
            main.removeCallbacks(trying);   // it went out in time: nothing to say
            // Always with a ping behind it: the TV's answer tells a change that arrived from one written into a
            // dead connection, which is sent again after the reconnect.
            if (link.probe(now(), true)) send(PINGREQ);
        } catch (IOException e) {
            Log.w(TAG, "changesource " + s + ": " + e + " (sent again if the TV is back in time)");
        }
    }

    /** Runs on the main thread a little after Link.PENDING_MS: says so when the TV never took the input change. */
    private void tellNotSwitched() {
        String s = link.expired(now());
        if (s == null) return;
        Log.w(TAG, "the TV was not reachable for " + Link.PENDING_MS / 1000 + " s: input not changed to " + s);
        try {
            Toast.makeText(ctx, R.string.tv_source_not_changed, Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "toast: " + e);
        }
    }

    /**
     * What the bridge knows about its connection to the TV: is it still alive, and is an input change waiting for
     * it. Free of sockets and Android classes, so HisenseBridgeTest can drive it with a clock of its own. Times are
     * milliseconds on one clock that only goes forward.
     */
    static final class Link {
        /** A ping goes out this often. The TV drops a client it has not heard from for 1.5 x the 60 s keep-alive. */
        static final long PING_MS = 20_000;
        /** A ping the TV has not answered for this long: the connection is dead. */
        static final long PROBE_MS = 6_000;
        /** Heard from the TV this recently: a key needs no ping behind it. */
        static final long FRESH_MS = 2_000;
        /** An input change pressed while the TV is away is kept this long, then given up. */
        static final long PENDING_MS = 20_000;

        private long lastIn, lastPing, probeAt = -1;
        private boolean pongSeen;
        private String wanted;
        private long wantedAt;
        private boolean wantedSent;

        /** The TV accepted a new connection. */
        synchronized void connected(long now) {
            lastIn = lastPing = now;
            probeAt = -1;
        }

        /** The connection is gone. An input change written to it without an answer since counts as not sent. */
        synchronized void lost() {
            probeAt = -1;
            wantedSent = false;
        }

        /** A packet came from the TV (`pong`: it answers a ping). True the first time this TV answers a ping. */
        synchronized boolean inbound(long now, boolean pong) {
            lastIn = now;
            probeAt = -1;
            if (wantedSent) {   // the connection outlived the input change written to it: the TV has it
                wanted = null;
                wantedSent = false;
            }
            if (!pong || pongSeen) return false;
            pongSeen = true;
            return true;
        }

        /** True when the regular ping is due; the caller sends it. */
        synchronized boolean pingDue(long now) {
            if (now - lastPing < PING_MS) return false;
            lastPing = now;
            if (probeAt < 0) probeAt = now;
            return true;
        }

        /**
         * After a command was written: true when a ping should follow it, to learn whether the TV is still there.
         * Not while one is still unanswered, and for a key (`always` false) not while the TV was just heard.
         */
        synchronized boolean probe(long now, boolean always) {
            if (probeAt >= 0 || (!always && now - lastIn < FRESH_MS)) return false;
            probeAt = lastPing = now;
            return true;
        }

        /**
         * Why the connection counts as dead, or null while it does not. Only for a TV that has answered a ping
         * before: one that never does (none is known) is left alone, as the bridge did before it pinged.
         */
        synchronized String dead(long now) {
            if (!pongSeen || probeAt < 0 || now - probeAt < PROBE_MS) return null;
            return "no answer from the TV for " + (now - probeAt) / 1000 + " s";
        }

        /** The person asked for this input. A newer wish replaces an older one. */
        synchronized void want(String source, long now) {
            wanted = source;
            wantedAt = now;
            wantedSent = false;
        }

        /** The input to send now, or null: none asked for, already written, or asked for too long ago. */
        synchronized String toSend(long now) {
            return wanted != null && !wantedSent && now - wantedAt <= PENDING_MS ? wanted : null;
        }

        /** `source` was written to the connection. Whether the TV got it shows at the next inbound() or lost(). */
        synchronized void sent(String source) {
            if (source.equals(wanted)) wantedSent = true;
        }

        /** Once PENDING_MS is over: the input that never went out, to tell the person (once); else null. */
        synchronized String expired(long now) {
            if (wanted == null || now - wantedAt <= PENDING_MS) return null;
            String s = wantedSent ? null : wanted;
            wanted = null;
            wantedSent = false;
            return s;
        }
    }

    // --- minimal MQTT 3.1.1 (QoS 0 only) ---

    private synchronized void send(byte[] p) throws IOException {
        OutputStream o = out;
        java.net.Socket s = sock;
        if (o == null) throw new IOException("not connected");
        try {
            o.write(p);
            o.flush();
        } catch (IOException e) {
            // Broken: close it, so the reader stops waiting on it and connects again now, not a ping later.
            if (out == o) out = null;
            close(s);
            throw e;
        }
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

    static byte[] packet(int type, byte[] body) {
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

    /** The rest of a packet after its first byte: the length, then that many bytes. */
    static byte[] read(DataInputStream in) throws IOException {
        int len = 0, mul = 1, d;
        do {
            if (mul > 128 * 128 * 128) throw new IOException("bad packet length");   // four length bytes at most
            d = in.readUnsignedByte();
            len += (d & 0x7f) * mul;
            mul *= 128;
        } while ((d & 0x80) != 0);
        // A garbled length would ask for a huge array, and the OutOfMemoryError (not an Exception, so not caught
        // in run) would end the reader thread for good. As an IOException it is just one more reconnect.
        if (len > MAX_PACKET) throw new IOException("packet of " + len + " bytes");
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
