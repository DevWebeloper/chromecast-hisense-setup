package com.gathin.tvhome;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class LanGetTest {
    @Test public void parsesHostPortAndPath() {
        LanGet.Url u = LanGet.parse("http://192.168.1.50:8377/display/tv/secret");
        assertEquals("192.168.1.50", u.host);
        assertEquals(8377, u.port);
        assertEquals("/display/tv/secret", u.path);
        LanGet.Url plain = LanGet.parse("http://pc.lan/");
        assertEquals(80, plain.port);
        assertEquals("/", plain.path);
        assertEquals("/", LanGet.parse("http://pc.lan").path);
    }

    @Test public void refusesWhatItCannotSend() {
        assertNull(LanGet.parse("https://pc.lan/x"));
        assertNull(LanGet.parse("http://:8377/x"));
        assertNull(LanGet.parse("http://pc.lan:99999/x"));
        assertNull(LanGet.parse("http://pc.lan/a b"));
    }

    private static final String PC = "pc.lan:8377", TOGGLE = "http://pc.lan:8377/display/toggle/x",
            DESK = "http://pc.lan:8377/display/desk/x";

    @Test public void aBurstOfPressesIsOneRequest() {
        LanGet.Gate gate = new LanGet.Gate();
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 10_000));
        assertEquals(TOGGLE, gate.next(PC));
        gate.done(PC, TOGGLE);
        assertNull(gate.next(PC));
        // Nine more presses 400 ms apart, the PC long done with the first: each restarts the quiet time.
        long at = 10_000;
        for (int i = 0; i < 9; i++) assertEquals(LanGet.Gate.IGNORED, gate.press(PC, TOGGLE, at += 400));
        assertEquals(LanGet.Gate.IGNORED, gate.press(PC, TOGGLE, at + LanGet.QUIET_MS - 1));
        // A press on its own, after the quiet time, is sent again.
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, at + 2 * LanGet.QUIET_MS));
    }

    @Test public void aRequestStillWaitingIsNotSentAgain() {
        LanGet.Gate gate = new LanGet.Gate();
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 0));
        assertEquals(TOGGLE, gate.next(PC));
        // The PC is waking up: presses spaced out past the quiet time still find the first one unanswered.
        assertEquals(LanGet.Gate.WAITING, gate.press(PC, TOGGLE, 5_000));
        assertEquals(LanGet.Gate.WAITING, gate.press(PC, TOGGLE, 10_000));
        gate.done(PC, TOGGLE);
        assertNull(gate.next(PC));
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 15_000));
    }

    @Test public void requestsToOnePcGoOutInPressOrder() {
        LanGet.Gate gate = new LanGet.Gate();
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 0));
        // Another button for the same PC joins the running worker instead of racing it.
        assertEquals(LanGet.Gate.QUEUED, gate.press(PC, DESK, 300));
        assertEquals(LanGet.Gate.WAITING, gate.press(PC, DESK, 5_000));
        assertEquals(TOGGLE, gate.next(PC));
        assertEquals(TOGGLE, gate.next(PC));   // still the one in hand until it is done
        gate.done(PC, TOGGLE);
        assertEquals(DESK, gate.next(PC));
        gate.done(PC, DESK);
        assertNull(gate.next(PC));
        // Another PC has its own worker.
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 20_000));
        assertEquals(LanGet.Gate.START, gate.press("other.lan:80", "http://other.lan/x", 20_000));
    }

    @Test public void givingUpDropsWhatWaitsAndTheNextPressStartsAfresh() {
        LanGet.Gate gate = new LanGet.Gate();
        assertEquals(LanGet.Gate.START, gate.press(PC, TOGGLE, 0));
        assertEquals(LanGet.Gate.QUEUED, gate.press(PC, DESK, 100));
        gate.giveUp(PC);
        assertNull(gate.next(PC));
        gate.done(PC, TOGGLE);   // a worker that ends late changes nothing
        assertEquals(LanGet.Gate.START, gate.press(PC, DESK, 50_000));
        assertEquals(DESK, gate.next(PC));
    }

    @Test public void sequenceSplitsOnSemicolons() {
        assertArrayEquals(new String[] {"wol:a1:b2:c3:d4:e5:f6", "tvsource:HDMI1", "http://pc.lan:8377/display/tv/x"},
                RemoteKeys.sequence("wol:a1:b2:c3:d4:e5:f6 ; tvsource:HDMI1;http://pc.lan:8377/display/tv/x").toArray());
        assertEquals(Arrays.asList("home"), RemoteKeys.sequence("home"));
        assertEquals(Arrays.asList("home"), RemoteKeys.sequence(" ; home ;"));
    }
}
