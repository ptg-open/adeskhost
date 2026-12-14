package dev.adeskhost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalsTest {
    @Test
    fun remembersOnlyExactPairForFixedDuration() {
        var time = 10_000L
        var saved = emptyList<Approval>()
        val viewer = Viewer("sam", "192.168.1.31")
        val store = Approvals(saved, { saved = it }, { time })
        store.remember(viewer, Remember.NEVER)
        assertFalse(store.allows(viewer))

        for (duration in listOf(Remember.HOUR, Remember.DAY)) {
            val expiry = time + duration.milliseconds
            store.remember(viewer, duration)
            assertEquals(expiry, saved.single().expiresAt)
            val reopened = Approvals(saved, { saved = it }, { time })
            assertFalse(reopened.allows(viewer.copy(username = "Sam")))
            assertFalse(reopened.allows(viewer.copy(ip = "192.168.1.32")))
            time = expiry - 1L
            assertTrue(reopened.allows(viewer))
            assertEquals(expiry, saved.single().expiresAt)
            time++
            assertFalse(reopened.allows(viewer))
            assertTrue(saved.isEmpty())
        }

        store.remember(viewer, Remember.DAY)
        store.forget(viewer)
        assertFalse(store.allows(viewer))
        assertTrue(saved.isEmpty())
    }
}
