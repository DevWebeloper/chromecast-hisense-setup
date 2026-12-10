package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HisenseSourceTest {
    @Test public void readsTheInputFromASourceSwitch() {
        assertEquals("HDMI1", HisenseBridge.sourceOf(
                "{\"statetype\":\"sourceswitch\",\"sourceid\":\"HDMI1\",\"sourcename\":\"HDMI1\",\"is_signal\":1}"));
        assertEquals("HDMI2", HisenseBridge.sourceOf("{\"sourceid\":\"HDMI2\",\"statetype\":\"sourceswitch\"}"));
    }

    @Test public void otherStatesHaveNoInput() {
        assertNull(HisenseBridge.sourceOf("{\"statetype\":\"fake_sleep_1\",\"name\":\"\"}"));
        assertNull(HisenseBridge.sourceOf("{\"statetype\":\"app\",\"name\":\"Netflix\"}"));
        assertNull(HisenseBridge.sourceOf("{\"statetype\":\"sourceswitch\"}"));
        assertNull(HisenseBridge.sourceOf(null));
    }

    @Test public void unnamedAppIsHomeOnlyWhenTheTvSaysSo() {
        assertTrue(HisenseBridge.unnamedAppMeansHome("{\"statetype\":\"app\",\"name\":\"\"}", "HDMI2"));
        assertTrue(HisenseBridge.unnamedAppMeansHome(
                "{\"statetype\":\"sourceswitch\",\"sourceid\":\"HDMI2\"}", "HDMI2"));
        // A PC on HDMI1 that loses its signal (a switch to SteamOS game mode) stays on HDMI1.
        assertFalse(HisenseBridge.unnamedAppMeansHome(
                "{\"statetype\":\"sourceswitch\",\"sourceid\":\"HDMI1\",\"is_signal\":0}", "HDMI2"));
        assertFalse(HisenseBridge.unnamedAppMeansHome("{\"statetype\":\"fake_sleep_1\",\"name\":\"\"}", "HDMI2"));
        assertFalse(HisenseBridge.unnamedAppMeansHome(null, "HDMI2"));   // no fresh answer
    }
}
