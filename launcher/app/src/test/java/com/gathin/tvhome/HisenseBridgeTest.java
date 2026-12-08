package com.gathin.tvhome;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import org.junit.Test;

/** The parts of the TV connection that decide by themselves: is it dead, what to resend, how long to wait. */
public class HisenseBridgeTest {
    private static final long S = 1_000;

    /** A link whose TV has answered a ping, as every later check of a dead connection needs. */
    private static HisenseBridge.Link livePinged(long now) {
        HisenseBridge.Link l = new HisenseBridge.Link();
        l.connected(now);
        assertTrue(l.probe(now, true));
        assertTrue("first answer to a ping is reported", l.inbound(now + 10, true));
        return l;
    }

    // --- a dead connection (TV in standby, unplugged, restarted) ---

    @Test public void aQuietButAnsweringTvStaysConnected() {
        HisenseBridge.Link l = livePinged(0);
        for (long t = 3 * S; t < 10 * 60 * S; t += 3 * S) {
            assertNull("alive at " + t, l.dead(t));
            if (l.pingDue(t)) assertFalse("later answers are not news", l.inbound(t + 50, true));
        }
    }

    @Test public void pingsGoOutEveryTwentySeconds() {
        HisenseBridge.Link l = livePinged(0);
        assertFalse(l.pingDue(19 * S));
        assertTrue(l.pingDue(20 * S));
        assertFalse("not twice", l.pingDue(21 * S));
        l.inbound(21 * S, true);
        assertFalse(l.pingDue(39 * S));
        assertTrue(l.pingDue(40 * S));
    }

    @Test public void anUnansweredPingMeansDead() {
        HisenseBridge.Link l = livePinged(0);
        assertTrue(l.pingDue(20 * S));
        assertNull("still waiting for the answer", l.dead(25 * S));
        assertNotNull("the TV went away without closing", l.dead(26 * S));
    }

    @Test public void anyPacketFromTheTvCountsAsAlive() {
        HisenseBridge.Link l = livePinged(0);
        assertTrue(l.pingDue(20 * S));
        l.inbound(24 * S, false);   // a picture broadcast, not the ping's answer
        assertNull(l.dead(30 * S));
    }

    @Test public void aKeyOnADeadConnectionIsFoundOutInSeconds() {
        HisenseBridge.Link l = livePinged(0);
        l.inbound(5 * S, false);
        // 8 s later the TV is gone; the key is written anyway, with a ping behind it
        assertTrue(l.probe(13 * S, false));
        assertFalse("one unanswered ping is enough", l.probe(14 * S, false));
        assertNull(l.dead(18 * S));
        assertNotNull(l.dead(19 * S));
    }

    @Test public void aKeyRightAfterTheTvSpokeNeedsNoPing() {
        HisenseBridge.Link l = livePinged(0);
        l.inbound(5 * S, false);
        assertFalse(l.probe(6 * S, false));
        assertTrue("an input change always gets one", l.probe(6 * S, true));
    }

    @Test public void aTvThatNeverAnsweredAPingIsNeverCalledDead() {
        HisenseBridge.Link l = new HisenseBridge.Link();
        l.connected(0);
        assertTrue(l.probe(0, true));
        assertTrue(l.pingDue(20 * S));
        assertNull("as before the bridge pinged: no reconnect loop", l.dead(10 * 60 * S));
    }

    @Test public void aNewConnectionStartsClean() {
        HisenseBridge.Link l = livePinged(0);
        assertTrue(l.pingDue(20 * S));
        assertNotNull(l.dead(30 * S));
        l.lost();
        l.connected(40 * S);
        assertNull(l.dead(50 * S));
        assertFalse(l.pingDue(59 * S));
        assertTrue(l.pingDue(60 * S));
    }

    // --- an input change pressed while the TV is away ---

    @Test public void anInputChangeWaitsForTheTvAndGoesOutOnce() {
        HisenseBridge.Link l = livePinged(0);
        l.lost();
        l.want("HDMI1", 100 * S);
        assertEquals("HDMI1", l.toSend(100 * S));
        l.connected(108 * S);
        assertEquals("HDMI1", l.toSend(108 * S));
        l.sent("HDMI1");
        assertNull("not twice on one connection", l.toSend(109 * S));
        l.inbound(109 * S, true);
        assertNull(l.toSend(110 * S));
        assertNull("it arrived: nothing to tell", l.expired(200 * S));
    }

    @Test public void anInputChangeWrittenIntoADeadConnectionIsSentAgain() {
        HisenseBridge.Link l = livePinged(0);
        l.want("HDMI2", 50 * S);
        assertEquals("HDMI2", l.toSend(50 * S));
        l.sent("HDMI2");
        assertTrue(l.probe(50 * S, true));
        assertNotNull(l.dead(56 * S));
        l.lost();
        l.connected(58 * S);
        assertEquals("HDMI2", l.toSend(58 * S));
    }

    @Test public void anOldInputChangeIsNotSentLate() {
        HisenseBridge.Link l = new HisenseBridge.Link();
        l.want("HDMI1", 0);
        assertEquals("HDMI1", l.toSend(20 * S));
        assertNull("the TV came back too late", l.toSend(20 * S + 1));
        assertNull("not over yet", l.expired(20 * S));
        assertEquals("HDMI1", l.expired(20 * S + 500));
        assertNull("told once", l.expired(21 * S));
        l.connected(30 * S);
        assertNull(l.toSend(30 * S));
    }

    @Test public void theNewestInputChangeWins() {
        HisenseBridge.Link l = new HisenseBridge.Link();
        l.want("HDMI1", 0);
        l.want("HDMI2", 5 * S);
        assertEquals("HDMI2", l.toSend(6 * S));
        assertNull("the newer one still has time", l.expired(21 * S));
        l.sent("HDMI1");   // the older one finishing late does not mark the newer one as sent
        assertEquals("HDMI2", l.toSend(7 * S));
    }

    @Test public void anInputChangeLostWithTheConnectionIsToldWhenTheTvStaysAway() {
        HisenseBridge.Link l = livePinged(0);
        l.want("HDMI1", 10 * S);
        l.sent("HDMI1");
        l.lost();
        assertEquals("HDMI1", l.expired(31 * S));
    }

    @Test public void aSentInputChangeIsNotReportedOnATvThatDoesNotAnswerPings() {
        HisenseBridge.Link l = new HisenseBridge.Link();
        l.connected(0);
        l.want("HDMI1", 10 * S);
        l.sent("HDMI1");
        assertNull("no false alarm", l.expired(31 * S));
        assertNull(l.toSend(31 * S));
    }

    // --- waiting between attempts, and the TV saying no ---

    @Test public void retriesStartQuickAndSettleAtTenSeconds() {
        assertEquals(1_000, HisenseBridge.retryDelay(0, false));
        assertEquals(1_000, HisenseBridge.retryDelay(1, false));
        assertEquals(2_000, HisenseBridge.retryDelay(2, false));
        assertEquals(5_000, HisenseBridge.retryDelay(3, false));
        for (int f = 4; f < 5_000; f += 37) assertEquals(10_000, HisenseBridge.retryDelay(f, false));
        assertEquals("never a tight loop", 10_000, HisenseBridge.retryDelay(Integer.MAX_VALUE, false));
    }

    @Test public void aTvThatRefusesIsAskedOnceAMinute() {
        for (int f = 0; f < 10; f++) assertEquals(60_000, HisenseBridge.retryDelay(f, true));
    }

    @Test public void connackSaysWhenTheTvWantsPairing() {
        assertNull(HisenseBridge.connackError(new byte[]{0, 0}));
        assertNull("session-present flag set", HisenseBridge.connackError(new byte[]{1, 0}));
        assertTrue(HisenseBridge.connackError(new byte[]{0, 5}).contains("paired again"));
        assertTrue(HisenseBridge.connackError(new byte[]{0, 4}).contains("paired again"));
        assertTrue(HisenseBridge.connackError(new byte[]{0, 3}).contains("code 3"));
        assertFalse(HisenseBridge.connackError(new byte[]{0, 3}).contains("paired"));
        assertNotNull(HisenseBridge.connackError(new byte[]{0}));
        assertNotNull(HisenseBridge.connackError(new byte[0]));
        assertNotNull(HisenseBridge.connackError(null));
    }

    // --- packets ---

    private static byte[] readBack(byte[] packet) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(packet));
        in.readUnsignedByte();
        return HisenseBridge.read(in);
    }

    @Test public void packetsOfEverySizeReadBackWhole() throws IOException {
        for (int n : new int[]{0, 1, 127, 128, 300, 16_383, 16_384, 70_000}) {
            byte[] body = new byte[n];
            for (int i = 0; i < n; i++) body[i] = (byte) (i * 31);
            byte[] p = HisenseBridge.packet(0x30, body);
            assertEquals(0x30, p[0]);
            assertArrayEquals("size " + n, body, readBack(p));
        }
    }

    @Test public void aGarbledLengthIsAnErrorNotAHugeArray() {
        for (byte[] p : new byte[][]{
                {0x30, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x7f},                 // 268 MB
                {0x30, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x01},     // five length bytes
                {0x30, (byte) 0x81, (byte) 0x80, 0x40}}) {                           // just over the cap
            try {
                readBack(p);
                fail("read a packet with a bad length");
            } catch (IOException expected) {
                assertFalse(expected instanceof java.io.EOFException);
            }
        }
    }

    @Test public void aCutOffPacketIsAnError() {
        try {
            readBack(new byte[]{0x30, 5, 1, 2});
            fail();
        } catch (IOException expected) {
        }
    }
}
