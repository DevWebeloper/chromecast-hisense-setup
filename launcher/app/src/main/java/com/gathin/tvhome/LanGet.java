package com.gathin.tvhome;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "http://host:port/path" target: one plain HTTP GET to a computer on the local network, e.g. a PC's own small
 * endpoint that switches its screens. A bare socket, as HisenseBridge's DIAL calls: Android's cleartext policy
 * would otherwise need every address listed in advance.
 *
 * A request is sent at most once. While the PC can't be reached at all (asleep, e.g. right after "wol:") the
 * connection is tried again for a while: nothing has gone out yet, so that can't run the request twice. Once
 * connected it is never sent again, not even when no answer comes: the PC may still be acting on it, and a
 * "toggle" that runs twice is no toggle. 503 ("not ready yet") is the one answer that is asked again. A burst of
 * presses of one button is one request (Gate), and a toast says so when the PC answers with an error or not at all.
 */
final class LanGet {
    private static final String TAG = "LanGet";
    private static final Pattern URL = Pattern.compile("http://([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?(/[\\x21-\\x7e]*)?");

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

    /**
     * Which presses become a request. Per URL: presses closer together than QUIET_MS are one burst and only its
     * first is sent (every press restarts the quiet time, so mashing a button sends one request, not one each time
     * the PC is done), and a URL that still waits for its answer is not sent again. Per PC (host:port): one worker
     * sends the waiting URLs one at a time in the order they were pressed, so "toggle" then "desk" can't arrive the
     * other way round once a sleeping PC wakes. No Android in here: the tests give the time.
     */
    static final class Gate {
        static final int IGNORED = 0, QUEUED = 1, START = 2, WAITING = 3;

        private final Map<String, Long> lastPress = new HashMap<>();
        /** By PC, while a worker runs for it: the URLs not answered yet, the first being the one in hand. */
        private final Map<String, Deque<String>> waiting = new HashMap<>();

        /**
         * START: the caller runs a worker for this PC. QUEUED: the running one will send it. IGNORED: nothing, part
         * of a burst. WAITING: nothing, this URL was sent or is about to be and has no answer yet.
         */
        synchronized int press(String pc, String url, long now) {
            Long last = lastPress.put(url, now);
            if (last != null && now - last < QUIET_MS) return IGNORED;
            Deque<String> urls = waiting.get(pc);
            if (urls != null) {
                if (urls.contains(url)) return WAITING;
                urls.add(url);
                return QUEUED;
            }
            urls = new ArrayDeque<>();
            urls.add(url);
            waiting.put(pc, urls);
            return START;
        }

        /** The worker's next URL; null ends the worker, and the next press starts a new one. */
        synchronized String next(String pc) {
            Deque<String> urls = waiting.get(pc);
            String url = urls == null ? null : urls.peek();
            if (url == null) waiting.remove(pc);
            return url;
        }

        /** The worker is through with this URL: answered, or sent with no answer. */
        synchronized void done(String pc, String url) {
            Deque<String> urls = waiting.get(pc);
            if (urls != null) urls.remove(url);
        }

        /** The PC can't be reached: what waits behind would only wait as long again. The worker must end now. */
        synchronized void giveUp(String pc) {
            waiting.remove(pc);
        }
    }

    // A burst in the PC's log had presses 0.2-0.7 s apart; presses meant one by one were 4.6 s apart or more.
    static final long QUIET_MS = 2_000;
    private static final long RETRY_FOR_MS = 45_000, RETRY_EVERY_MS = 2_000;
    private static final int CONNECT_MS = 1_500;
    // Longer than the 30 s the PC's endpoint gives its own command, plus the seconds a PC that just woke needs
    // before it runs anything: a slow answer must not read as none. Nothing is sent again when it runs out.
    private static final int ANSWER_MS = 40_000;
    /** fetch() results that are not an HTTP status. */
    private static final int UNREACHABLE = -1, NO_ANSWER = -2;
    private static final Gate GATE = new Gate();

    /** Sends the GET off the caller's (main) thread, unless the Gate says this press is part of a burst. */
    static void send(Context ctx, String url) {
        Url u = parse(url);
        if (u == null) {
            Log.w(TAG, "not a plain http:// URL");
            return;
        }
        String pc = u.host + ":" + u.port;
        // elapsedRealtime: it never jumps, as the wall clock does when the time is set.
        int press = GATE.press(pc, url.trim(), SystemClock.elapsedRealtime());
        Context app = ctx.getApplicationContext();
        if (press == Gate.IGNORED) Log.i(TAG, pc + ": press ignored, part of a burst");
        if (press == Gate.WAITING) {
            // A press well after the first, while the PC wakes up or still works on it: say so, or the button
            // looks dead. Not sent again: a second "toggle" would undo the first.
            Log.i(TAG, pc + ": press ignored, still waiting for its answer");
            toast(app, app.getString(R.string.lan_get_waiting), Toast.LENGTH_SHORT);
        }
        if (press != Gate.START) return;
        new Thread(() -> work(app, pc), "lan-get").start();
    }

    private static void work(Context app, String pc) {
        boolean ended = false;
        try {
            String url;
            while ((url = GATE.next(pc)) != null) {
                Url u = parse(url);
                int status = u == null ? NO_ANSWER : fetch(app, pc, u);
                if (status == UNREACHABLE) {
                    GATE.giveUp(pc);
                    break;
                }
                GATE.done(pc, url);
                if (status == NO_ANSWER) toast(app, app.getString(R.string.lan_get_no_answer), Toast.LENGTH_LONG);
                else if (status < 200 || status > 299) {
                    toast(app, app.getString(R.string.lan_get_error, status), Toast.LENGTH_LONG);
                }
            }
            ended = true;
        } finally {
            // Died on something unforeseen: without this its URLs would wait for ever and every press be ignored.
            if (!ended) GATE.giveUp(pc);
        }
    }

    /** The PC's answer (an HTTP status); NO_ANSWER when the request went out and none came; UNREACHABLE when it never went out. */
    private static int fetch(Context app, String pc, Url u) {
        long until = SystemClock.elapsedRealtime() + RETRY_FOR_MS;
        boolean told = false;
        while (true) {
            Socket s = connect(u);
            if (s != null) {
                int status;
                try {
                    status = exchange(s, u);
                } catch (IOException e) {
                    // Sent, or partly sent: the PC may be acting on it, so it is not sent again.
                    Log.i(TAG, pc + " gave no answer: " + e.getClass().getSimpleName());
                    return NO_ANSWER;
                } finally {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                Log.i(TAG, pc + " answered " + status);   // never the path: it holds a token
                if (status != 503) return status;
            } else if (!told) {
                // Once, so the wait for a PC that is waking up doesn't look like a dead button (and get mashed).
                told = true;
                toast(app, app.getString(R.string.lan_get_waiting), Toast.LENGTH_SHORT);
            }
            if (SystemClock.elapsedRealtime() > until) {
                if (s != null) return 503;
                Log.i(TAG, pc + " not reached, giving up");
                toast(app, app.getString(R.string.lan_get_no_answer), Toast.LENGTH_LONG);
                return UNREACHABLE;
            }
            try {
                Thread.sleep(RETRY_EVERY_MS);
            } catch (InterruptedException e) {
                return UNREACHABLE;
            }
        }
    }

    /** A connection to the PC, or null while it can't be reached. Nothing has been sent either way. */
    private static Socket connect(Url u) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(u.host, u.port), CONNECT_MS);
            return s;
        } catch (IOException | RuntimeException e) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
            return null;
        }
    }

    private static int exchange(Socket s, Url u) throws IOException {
        s.setSoTimeout(ANSWER_MS);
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

    /** From any thread: a toast has to be made on the main one. Never the URL in the text: it holds a token. */
    private static void toast(Context app, String text, int length) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, text, length).show());
    }
}
