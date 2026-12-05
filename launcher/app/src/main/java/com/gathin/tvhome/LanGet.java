package com.gathin.tvhome;

import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "http://host:port/path" target: one plain HTTP GET to a computer on the local network, e.g. a PC's own small
 * endpoint that switches its screens. A bare socket, as HisenseBridge's DIAL calls: Android's cleartext policy
 * would otherwise need every address listed in advance. Retried for a while while the PC does not answer, so a
 * GET sent right after "wol:" still lands once the PC is awake. Any answer ends it but 503 ("not ready yet"):
 * repeating a request the PC answered with an error would only repeat the failure.
 */
final class LanGet {
    private static final String TAG = "LanGet";
    private static final Pattern URL = Pattern.compile("http://([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?(/[\\x21-\\x7e]*)?");
    private static final long RETRY_FOR_MS = 45_000, RETRY_EVERY_MS = 2_000;

    static final class Url {
        final String host, path;
        final int port;

        Url(String host, int port, String path) {
            this.host = host;
            this.port = port;
            this.path = path;
        }
    }

    private LanGet() { }

    /** The parts of a plain http:// URL, or null for anything else (https, no host, a bad port, spaces). */
    static Url parse(String url) {
        Matcher m = URL.matcher(url.trim());
        if (!m.matches()) return null;
        int port = m.group(2) == null ? 80 : Integer.parseInt(m.group(2));
        if (port < 1 || port > 65_535) return null;
        return new Url(m.group(1), port, m.group(3) == null ? "/" : m.group(3));
    }

    /** Sends the GET off the caller's (main) thread, retrying until the PC answers (503 aside) or about 45 seconds pass. */
    static void send(String url) {
        Url u = parse(url);
        if (u == null) {
            Log.w(TAG, "not a plain http:// URL");
            return;
        }
        new Thread(() -> {
            long until = System.currentTimeMillis() + RETRY_FOR_MS;
            while (true) {
                try {
                    int status = get(u);
                    Log.i(TAG, u.host + ":" + u.port + " answered " + status);   // never the path: it holds a token
                    if (status != 503) return;
                } catch (IOException e) {
                    Log.i(TAG, u.host + ":" + u.port + " not answering yet: " + e.getClass().getSimpleName());
                }
                if (System.currentTimeMillis() > until) return;
                try {
                    Thread.sleep(RETRY_EVERY_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "lan-get").start();
    }

    private static int get(Url u) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(u.host, u.port), 1_500);
            s.setSoTimeout(20_000);
            OutputStream o = s.getOutputStream();
            o.write(("GET " + u.path + " HTTP/1.0\r\nHost: " + u.host + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            o.flush();
            InputStream in = s.getInputStream();
            byte[] head = new byte[12];
            int n = 0;
            while (n < head.length) {
                int r = in.read(head, n, head.length - n);
                if (r < 0) break;
                n += r;
            }
            String line = new String(head, 0, n, StandardCharsets.US_ASCII);
            if (n < 12 || !line.startsWith("HTTP/1.")) throw new IOException("not HTTP");
            try {
                return Integer.parseInt(line.substring(9, 12));
            } catch (NumberFormatException e) {
                throw new IOException("bad status");
            }
        }
    }
}
