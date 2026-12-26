package net.mx1d.market

import net.mx1d.market.utils.formatDuration
import net.mx1d.market.utils.parseDuration
import net.mx1d.market.utils.parseMoney
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NumbersTest {

    @Test
    fun `prices are whole coins`() {
        assertEquals(1500, parseMoney("1500"))
        assertEquals(1500, parseMoney("1,500"))
        assertEquals(1_234_567, parseMoney("1,234,567"))
        assertEquals(1500, parseMoney(" 1.5K "))
        assertEquals(2_000_000, parseMoney("2m"))
        listOf("", "1.5", "-5", "1e9", "k", "NaN", "1,5k", "1.2345k", "99999999999999999999").forEach { assertNull(parseMoney(it), it) }
    }

    @Test
    fun `durations`() {
        assertEquals(90_000, parseDuration("1m30s"))
        assertEquals(86_400_000, parseDuration("1D"))
        listOf("", "5", "h", "1h x", "0s").forEach { assertNull(parseDuration(it), it) }

        assertEquals("1d 4h", formatDuration(100_800_000 + 59_000))
        assertEquals("1s", formatDuration(1))
        assertEquals("0s", formatDuration(-5))
    }
}
