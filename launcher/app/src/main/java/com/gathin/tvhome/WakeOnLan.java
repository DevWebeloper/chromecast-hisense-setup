package com.gathin.tvhome;

import android.util.Log;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** "wol:<mac>" target: wakes a computer on the local network with a Wake-on-LAN magic packet. */
final class WakeOnLan {
    private static final String TAG = "WakeOnLan";

    private WakeOnLan() { }

    /** 6 x 0xFF, then the MAC 16 times; null for a MAC that is not six hex pairs (":" or "-" between them). */
    static byte[] packet(String mac) {
        String[] parts = mac.trim().split("[:-]");
        if (parts.length != 6) return null;
        byte[] p = new byte[102];
        for (int i = 0; i < 6; i++) p[i] = (byte) 0xff;
        for (int i = 0; i < 6; i++) {
            if (!parts[i].matches("[0-9a-fA-F]{2}")) return null;
            byte b = (byte) Integer.parseInt(parts[i], 16);
            for (int r = 0; r < 16; r++) p[6 + r * 6 + i] = b;
        }
        return p;
    }

    /** Broadcasts the packet on ports 9 and 7, off the caller's (main) thread. */
    static void send(String mac) {
        byte[] p = packet(mac);
        if (p == null) {
            Log.w(TAG, "not a MAC address: " + mac);
            return;
        }
        new Thread(() -> {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setBroadcast(true);
                InetAddress all = InetAddress.getByName("255.255.255.255");
                for (int port : new int[] {9, 7}) socket.send(new DatagramPacket(p, p.length, all, port));
                Log.i(TAG, "sent to " + mac);
            } catch (IOException e) {
                Log.w(TAG, "send to " + mac + ": " + e);
            }
        }, "wake-on-lan").start();
    }
}
