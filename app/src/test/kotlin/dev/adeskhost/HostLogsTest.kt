package dev.adeskhost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostLogsTest {
    @Test
    fun keepsLatestTwoHundredEntriesAndCanClearThem() {
        var time = 0L
        val logs = HostLogs { time++ }
        repeat(201) { logs.add(HostEvent.CONNECTED, Transport.WEB) }
        val entries = logs.snapshot()
        assertEquals(HostLogs.LIMIT, entries.size)
        assertEquals(LogEntry(1, Transport.WEB, HostEvent.CONNECTED), entries.first())
        assertEquals(LogEntry(200, Transport.WEB, HostEvent.CONNECTED), entries.last())
        logs.clear()
        assertTrue(logs.snapshot().isEmpty())
        assertEquals(HostLogs.LIMIT, entries.size)
    }
}
