package com.anki.loomi.chat

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ChatSchedulesTest {
    @Test fun requireUnambiguousFutureTime(): Unit {
        val zone = ZoneId.of("America/New_York")
        assertNull(parseSchedule("2026-03-08 02:30", zone, 0))
        assertNull(parseSchedule("2026-11-01 01:30", zone, 0))
        assertNull(parseSchedule("2026-02-30 08:00", zone, 0))
        assertNull(parseSchedule("1970-01-01 00:00", zone, 18000))
        assertEquals(18060L, parseSchedule("1970-01-01 00:01", zone, 18000))
    }
}
