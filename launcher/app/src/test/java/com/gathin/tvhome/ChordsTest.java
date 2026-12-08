package com.gathin.tvhome;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ChordsTest {
    private static final int L3 = 106, R3 = 107, START = 108;

    private static int names(String name) {
        switch (name) {
            case "KEYCODE_BUTTON_THUMBL": return L3;
            case "KEYCODE_BUTTON_THUMBR": return R3;
            default: return 0;
        }
    }

    private static Chords chords(String... entries) {
        return Chords.parse(Arrays.asList(entries), ChordsTest::names);
    }

    @Test public void parsesOnlyPlusEntries() {
        assertTrue(chords("108:playpause", "hold:106:sleep").isEmpty());
        assertFalse(chords("KEYCODE_BUTTON_THUMBL+KEYCODE_BUTTON_THUMBR:wol:a1:b2:c3:d4:e5:f6").isEmpty());
        assertFalse(chords("106+107:home").isEmpty());
        assertTrue(chords("106+:home", "+107:home", "106+107:", "106+106:home", "FOO+107:home").isEmpty());
    }

    @Test public void aButtonAloneIsALonePress() {
        Chords c = chords("106+107:wol:a1:b2:c3:d4:e5:f6");
        List<String> opened = new ArrayList<>();
        List<Integer> lone = new ArrayList<>();
        assertTrue(c.handle(L3, true, 0, opened::add, lone::add));
        assertTrue(c.handle(L3, false, 0, opened::add, lone::add));
        assertEquals(Arrays.asList(L3), lone);
        // Both: the combo, and neither release is a lone press.
        lone.clear();
        c.handle(L3, true, 0, opened::add, lone::add);
        c.handle(R3, true, 0, opened::add, lone::add);
        c.handle(R3, false, 0, opened::add, lone::add);
        c.handle(L3, false, 0, opened::add, lone::add);
        assertEquals(1, opened.size());
        assertTrue(lone.isEmpty());
        // A release with no press seen (the helper started mid-press) is nothing.
        c.handle(R3, false, 0, opened::add, lone::add);
        assertTrue(lone.isEmpty());
    }

    @Test public void firesOnceWhenBothAreDown() {
        Chords c = chords("KEYCODE_BUTTON_THUMBL+KEYCODE_BUTTON_THUMBR:wol:a1:b2:c3:d4:e5:f6");
        List<String> opened = new ArrayList<>();
        assertTrue(c.handle(L3, true, 0, opened::add));
        assertTrue(opened.isEmpty());
        assertTrue(c.handle(R3, true, 0, opened::add));
        assertEquals(Arrays.asList("wol:a1:b2:c3:d4:e5:f6"), opened);
        assertTrue(c.handle(R3, true, 1, opened::add));      // auto-repeat: no second fire
        assertTrue(c.handle(L3, false, 0, opened::add));
        assertTrue(c.handle(R3, false, 0, opened::add));
        assertEquals(1, opened.size());
        c.handle(R3, true, 0, opened::add);                   // other order, after both were let go
        c.handle(L3, true, 0, opened::add);
        assertEquals(2, opened.size());
    }

    @Test public void oneButtonAloneFiresNothingAndOtherKeysPass() {
        Chords c = chords("106+107:home");
        List<String> opened = new ArrayList<>();
        assertTrue(c.handle(L3, true, 0, opened::add));
        assertTrue(c.handle(L3, false, 0, opened::add));
        assertTrue(opened.isEmpty());
        assertFalse(c.handle(START, true, 0, opened::add));
    }

    @Test public void resetForgetsAButtonWhoseReleaseWasLost() {
        Chords c = chords("106+107:wol", "106:mute", "107:playpause");
        List<String> opened = new ArrayList<>();
        List<Integer> lone = new ArrayList<>();
        // L3 goes down and the controller drops off: no UP. Without the reset, R3 alone would now fire the combo.
        c.handle(L3, true, 0, opened::add, lone::add);
        c.reset();
        c.handle(R3, true, 0, opened::add, lone::add);
        c.handle(R3, false, 0, opened::add, lone::add);
        assertTrue(opened.isEmpty());
        assertEquals(Arrays.asList(R3), lone);
        // L3's UP, should it still come, is no lone press; and the combo still works afterwards.
        c.handle(L3, false, 0, opened::add, lone::add);
        assertEquals(Arrays.asList(R3), lone);
        c.handle(L3, true, 0, opened::add, lone::add);
        c.handle(R3, true, 0, opened::add, lone::add);
        assertEquals(Arrays.asList("wol"), opened);
    }

    @Test public void resetAfterAFiredComboLetsItFireAgain() {
        Chords c = chords("106+107:wol");
        List<String> opened = new ArrayList<>();
        c.handle(L3, true, 0, opened::add);
        c.handle(R3, true, 0, opened::add);
        c.reset();   // both releases lost
        c.handle(L3, true, 0, opened::add);
        c.handle(R3, true, 0, opened::add);
        assertEquals(Arrays.asList("wol", "wol"), opened);
    }

    @Test public void magicPacket() {
        byte[] p = WakeOnLan.packet("a1:b2:c3:d4:e5:f6");
        assertEquals(102, p.length);
        for (int i = 0; i < 6; i++) assertEquals((byte) 0xff, p[i]);
        byte[] mac = {(byte) 0xa1, (byte) 0xb2, (byte) 0xc3, (byte) 0xd4, (byte) 0xe5, (byte) 0xf6};
        for (int r = 0; r < 16; r++) assertArrayEquals(mac, Arrays.copyOfRange(p, 6 + r * 6, 12 + r * 6));
        assertArrayEquals(p, WakeOnLan.packet("A1-B2-C3-D4-E5-F6"));
        assertNull(WakeOnLan.packet("a1:b2:c3:d4:e5"));
        assertNull(WakeOnLan.packet("zz:b2:c3:d4:e5:f6"));
    }
}
