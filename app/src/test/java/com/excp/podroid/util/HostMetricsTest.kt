package com.excp.podroid.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostMetricsTest {

    @Test
    fun formatGb_formatsSmallValuesWithDecimal() {
        assertEquals("1.5 GB", HostMetrics.formatGb(1.5))
        assertEquals("12 GB", HostMetrics.formatGb(12.4))
    }

    @Test
    fun processVmRssMb_returnsNullForMissingPid() {
        assertNull(HostMetrics.processVmRssMb(-1))
    }
}
