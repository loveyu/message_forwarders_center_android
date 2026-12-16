package info.loveyu.mfca.debug

import info.loveyu.mfca.notification.CapturedNotificationRecord
import info.loveyu.mfca.notification.TimeRange
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DebugApiNotificationHandlersTest {

    @Test
    fun `parseTimeRange handles valid aliases and rejects unknown values`() {
        assertEquals(TimeRange.ALL, DebugApiNotificationHandlers.parseTimeRange(null))
        assertEquals(TimeRange.ALL, DebugApiNotificationHandlers.parseTimeRange(""))
        assertEquals(TimeRange.ALL, DebugApiNotificationHandlers.parseTimeRange("ALL"))
        assertEquals(TimeRange.TODAY, DebugApiNotificationHandlers.parseTimeRange("today"))
        assertEquals(TimeRange.WEEK, DebugApiNotificationHandlers.parseTimeRange("Week"))
        assertEquals(TimeRange.MONTH, DebugApiNotificationHandlers.parseTimeRange(" month "))
        assertNull(DebugApiNotificationHandlers.parseTimeRange("year"))
    }

    @Test
    fun `parseCapturedStatus handles blank valid statuses and rejects unknown values`() {
        assertEquals("", DebugApiNotificationHandlers.parseCapturedStatus(null))
        assertEquals("", DebugApiNotificationHandlers.parseCapturedStatus(" "))
        assertEquals(
            CapturedNotificationRecord.STATUS_FORWARDED,
            DebugApiNotificationHandlers.parseCapturedStatus("FORWARDED"),
        )
        assertEquals(
            CapturedNotificationRecord.STATUS_IGNORED,
            DebugApiNotificationHandlers.parseCapturedStatus("ignored"),
        )
        assertEquals(
            CapturedNotificationRecord.STATUS_DEDUPED,
            DebugApiNotificationHandlers.parseCapturedStatus("deduped"),
        )
        assertEquals(
            CapturedNotificationRecord.STATUS_DROPPED,
            DebugApiNotificationHandlers.parseCapturedStatus("dropped"),
        )
        assertNull(DebugApiNotificationHandlers.parseCapturedStatus("unknown"))
    }

    @Test
    fun `parseIds merges single id and array while filtering invalid values`() {
        val obj = JSONObject("""{"id": 5, "ids": [3, 5, 0, -2, 12, "bad"]}""")
        assertEquals(listOf(5L, 3L, 12L), DebugApiNotificationHandlers.parseIds(obj))
    }

    @Test
    fun `parseLimit and parseOffset clamp boundary values`() {
        assertEquals(50, DebugApiNotificationHandlers.parseLimit(null))
        assertEquals(1, DebugApiNotificationHandlers.parseLimit("0"))
        assertEquals(200, DebugApiNotificationHandlers.parseLimit("999"))
        assertEquals(0, DebugApiNotificationHandlers.parseOffset(null))
        assertEquals(0, DebugApiNotificationHandlers.parseOffset("-10"))
        assertEquals(40, DebugApiNotificationHandlers.parseOffset("40"))
    }
}
