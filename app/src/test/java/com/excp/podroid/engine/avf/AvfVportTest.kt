package com.excp.podroid.engine.avf

import com.excp.podroid.data.repository.PortForwardRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AvfVportTest {
    @Test fun tcp_vport_equals_host_port() {
        assertEquals(9922, AvfVport.forRule(PortForwardRule(9922, 22, "tcp")))
    }

    @Test fun udp_vport_is_offset() {
        assertEquals(5353 + 0x10000, AvfVport.forRule(PortForwardRule(5353, 5353, "udp")))
    }

    @Test fun tcp_and_udp_on_same_host_port_do_not_collide() {
        val tcp = AvfVport.forRule(PortForwardRule(5353, 5353, "tcp"))
        val udp = AvfVport.forRule(PortForwardRule(5353, 5353, "udp"))
        assertNotEquals(tcp, udp)
    }

    @Test fun udp_range_never_overlaps_tcp_range() {
        // Max TCP vport (65535) stays below the min UDP vport (1 + 0x10000).
        assertEquals(65535, AvfVport.forRule(PortForwardRule(65535, 1, "tcp")))
        assertEquals(1 + 0x10000, AvfVport.forRule(PortForwardRule(1, 1, "udp")))
    }

    @Test fun tcp_on_agent_ctl_port_is_remapped() {
        assertEquals(9100 + 0x20000, AvfVport.forRule(PortForwardRule(9100, 9100, "tcp")))
    }

    @Test fun tcp_on_host_bridge_port_is_remapped() {
        assertEquals(9101 + 0x20000, AvfVport.forRule(PortForwardRule(9101, 80, "tcp")))
    }

    @Test fun udp_on_reserved_host_ports_keeps_udp_offset() {
        assertEquals(9100 + 0x10000, AvfVport.forRule(PortForwardRule(9100, 9100, "udp")))
        assertEquals(9101 + 0x10000, AvfVport.forRule(PortForwardRule(9101, 9101, "udp")))
    }

    @Test fun ordinary_tcp_ports_next_to_reserved_ones_stay_identity() {
        assertEquals(9099, AvfVport.forRule(PortForwardRule(9099, 9099, "tcp")))
        assertEquals(9102, AvfVport.forRule(PortForwardRule(9102, 9102, "tcp")))
        assertEquals(5900, AvfVport.forRule(PortForwardRule(5900, 5900, "tcp")))
    }

    @Test fun no_rule_maps_onto_a_reserved_vport_and_all_vports_are_unique() {
        val reserved = setOf(
            VsockControlChannel.CTL_PORT.toInt(),
            com.excp.podroid.engine.hostbridge.HostTransport.AVF_VSOCK_PORT.toInt(),
            AvfDownloadsShare.DOWNLOADS_VSOCK_PORT,
        )
        val seen = HashSet<Int>()
        for (proto in listOf("tcp", "udp")) {
            for (port in 1..65535) {
                val vport = AvfVport.forRule(PortForwardRule(port, port, proto))
                assertFalse("$proto/$port -> reserved vport $vport", vport in reserved)
                assertTrue("$proto/$port -> duplicate vport $vport", seen.add(vport))
            }
        }
    }
}
