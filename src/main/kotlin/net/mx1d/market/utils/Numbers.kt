package net.mx1d.market.utils

import java.util.Locale

private val MONEY = Regex("""(\d{1,15}|\d{1,3}(?:,\d{3}){1,4})(\.\d{1,3})?([kmb]?)""")
private val DURATION = Regex("""(\d{1,6})([dhms])""")
private val UNITS = linkedMapOf("d" to 86_400_000L, "h" to 3_600_000L, "m" to 60_000L, "s" to 1000L)

fun formatNumber(number: Long): String = String.format(Locale.US, "%,d", number)

// 1500, 1,500 and 1.5k are the same, half a coin is nothing
fun parseMoney(text: String): Long? {
    val (whole, fraction, suffix) = MONEY.matchEntire(text.trim().lowercase())?.destructured ?: return null
    val zeros = when (suffix) {
        "k" -> 3
        "m" -> 6
        "b" -> 9
        else -> 0
    }
    return try {
        (whole.replace(",", "") + fraction).toBigDecimal().movePointRight(zeros).longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}

fun parseDuration(text: String): Long? {
    val parts = DURATION.findAll(text.trim().lowercase()).toList()
    if (parts.isEmpty() || parts.joinToString("") { it.value } != text.trim().lowercase()) return null
    return parts.sumOf { it.groupValues[1].toLong() * UNITS.getValue(it.groupValues[2]) }.takeIf { it > 0 }
}

// the two biggest units, 1d 4h or 12m 5s
fun formatDuration(millis: Long): String {
    // rounded up, so a running auction never shows 0s
    var left = (millis.coerceAtLeast(0) + 999) / 1000 * 1000
    val parts = UNITS.mapNotNull { (unit, length) ->
        val count = left / length
        left %= length
        if (count > 0) "$count$unit" else null
    }
    return parts.take(2).joinToString(" ").ifEmpty { "0s" }
}
