/*
 * Podroid - Rootless Podman for Android
 * Copyright (C) 2024-2026 Podroid contributors
 *
 * Maps a port-forward rule to its guest vsock rendezvous port.
 */
package com.excp.podroid.engine.avf

import com.excp.podroid.data.repository.PortForwardRule
import com.excp.podroid.engine.hostbridge.HostTransport

internal object AvfVport {
    /**
     * UDP vports are offset so a TCP and a UDP rule on the same host port don't
     * collide on the single vsock port space. TCP stays in [1, 65535]; UDP lands
     * in [65537, 131071]. The guest binds whatever vport it's told, so the offset
     * lives only here.
     */
    const val UDP_OFFSET = 0x10000  // 65536

    /**
     * Guest vsock ports already held by Podroid's own listeners: the agent's
     * control channel and podroid-hostd's host bridge. A TCP rule whose host
     * port equals one of these (9100 is the usual node_exporter port) is a
     * legitimate rule on every backend, so instead of rejecting it the vport is
     * moved to [RESERVED_REMAP_OFFSET] + hostPort, above the UDP range and below
     * the Downloads share's 200000.
     */
    private val RESERVED_GUEST_VPORTS = setOf(
        VsockControlChannel.CTL_PORT.toInt(),
        HostTransport.AVF_VSOCK_PORT.toInt(),
    )
    const val RESERVED_REMAP_OFFSET = 2 * UDP_OFFSET  // 131072

    fun forRule(rule: PortForwardRule): Int = when {
        rule.protocol == "udp" -> rule.hostPort + UDP_OFFSET
        rule.hostPort in RESERVED_GUEST_VPORTS -> rule.hostPort + RESERVED_REMAP_OFFSET
        else -> rule.hostPort
    }
}
