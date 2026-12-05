package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
}
