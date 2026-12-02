package com.excp.podroid.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalBridgeArgsTest {
    private val exe = "/lib/libpodroid-bridge.so"

    @Test fun `qemu and uml and avf respawn keep the kick`() {
        assertEquals(
            listOf(exe, "t.sock", "c.sock"),
            TerminalBridge.bridgeArgs(exe, "t.sock", "c.sock", skipKick = false).toList(),
        )
    }

    @Test fun `avf boot spawn passes nokick`() {
        assertEquals(
            listOf(exe, "t.sock", "c.sock", "nokick"),
            TerminalBridge.bridgeArgs(exe, "t.sock", "c.sock", skipKick = true).toList(),
        )
    }

    @Test fun `no ctrl socket passes an empty argv2 and keeps the kick`() {
        assertEquals(
            listOf(exe, "t.sock", ""),
            TerminalBridge.bridgeArgs(exe, "t.sock", null, skipKick = false).toList(),
        )
    }

    @Test fun `no ctrl socket with nokick keeps nokick at argv3`() {
        assertEquals(
            listOf(exe, "t.sock", "", "nokick"),
            TerminalBridge.bridgeArgs(exe, "t.sock", null, skipKick = true).toList(),
        )
    }
}
