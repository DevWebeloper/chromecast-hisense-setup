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

    @Test public void sequenceSplitsOnSemicolons() {
        assertArrayEquals(new String[] {"wol:a1:b2:c3:d4:e5:f6", "tvsource:HDMI1", "http://pc.lan:8377/display/tv/x"},
                RemoteKeys.sequence("wol:a1:b2:c3:d4:e5:f6 ; tvsource:HDMI1;http://pc.lan:8377/display/tv/x").toArray());
        assertEquals(Arrays.asList("home"), RemoteKeys.sequence("home"));
        assertEquals(Arrays.asList("home"), RemoteKeys.sequence(" ; home ;"));
    }
}
