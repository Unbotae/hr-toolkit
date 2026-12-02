package com.hrtoolkit.console.platform.transport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NodeInstallerTest {
    @Test void plainHostUsesTheDefaultNodePortAndRetainsExplicitPort() {
        assertEquals("https://10.0.0.12:18443", NodeInstaller.nodeAddress("10.0.0.12").toString());
        assertEquals("https://pc-a:10477", NodeInstaller.nodeAddress("pc-a:10477").toString());
        assertEquals("https://pc-a:10477", NodeInstaller.nodeAddress("https://pc-a:10477").toString());
        assertThrows(IllegalArgumentException.class, () -> NodeInstaller.nodeAddress("http://pc-a:10477"));
        assertThrows(IllegalArgumentException.class, () -> NodeInstaller.nodeAddress("https://user@pc-a:10477"));
        assertThrows(IllegalArgumentException.class, () -> NodeInstaller.nodeAddress("https://pc-a:10477/web"));
    }
}
