package com.excp.podroid.engine.hostbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPosterIdTest {
    private fun guest(id: Int?, seq: Int = 0) = AndroidNotificationPoster.guestId(id, seq)
    private fun android(guestId: Int) = AndroidNotificationPoster.androidId(guestId)

    @Test fun explicit_id_round_trips() {
        assertEquals(42, guest(42))
        assertEquals(android(guest(42)), android(guest(guest(42))))
    }

    @Test fun printed_auto_id_passed_back_updates_the_same_notification() {
        val printed = guest(null, seq = 7)
        assertEquals(android(printed), android(guest(printed)))
    }

    @Test fun auto_ids_do_not_collide_with_small_explicit_ids() {
        for (seq in listOf(0, 1, 0xFFFF, 0x10000)) {
            assertTrue(guest(null, seq) > 0xFFFF)
        }
        assertNotEquals(android(guest(1)), android(guest(null, seq = 1)))
    }

    @Test fun android_ids_stay_above_the_service_notification() {
        assertTrue(android(guest(0)) > 1001)
        assertTrue(android(guest(-1)) > 1001)
    }
}
