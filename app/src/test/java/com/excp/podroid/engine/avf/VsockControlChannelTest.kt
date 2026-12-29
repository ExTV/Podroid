package com.excp.podroid.engine.avf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VsockControlChannelTest {
    @Test fun add_line_yields_its_vport() {
        assertEquals(9922, VsockControlChannel.addVport("ADD 9922 tcp 127.0.0.1 22"))
        assertEquals(5353 + 0x10000, VsockControlChannel.addVport("ADD ${5353 + 0x10000} udp 127.0.0.1 5353"))
    }

    @Test fun other_commands_yield_null() {
        assertNull(VsockControlChannel.addVport("REMOVE 9922"))
        assertNull(VsockControlChannel.addVport("RESIZE 24 80"))
        assertNull(VsockControlChannel.addVport("ADDX 1"))
        assertNull(VsockControlChannel.addVport("ADD notaport tcp 127.0.0.1 22"))
    }
}
