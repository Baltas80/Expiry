package com.pagreylabs.expiry

import java.util.Calendar

internal object Gs1Barcode {
    data class Data(val gtin: String, val date: Long?, val nationalCode: String?)

    fun validGtin(value: String): Boolean =
        value.length in listOf(8, 12, 13, 14) && value.all { it in '0'..'9' } &&
            value.reversed().mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum() % 10 == 0

    fun parse(raw: String): Data? {
        val text = raw.trim().removePrefix("]d2").removePrefix("]C1").removePrefix("]Q3")
            .trimStart('\u001d')
        val values = mutableMapOf<String, String>()
        if (text.startsWith("(01)")) {
            val fields = Regex("\\((\\d{2,4})\\)([^()]*)").findAll(text).toList()
            fields.forEach { values[it.groupValues[1]] = it.groupValues[2].trimEnd('\u001d') }
        } else if (text.startsWith("01") && text.length >= 16) {
            var i = 0
            while (i < text.length) {
                if (text[i] == '\u001d') { i++; continue }
                val ai = if (text.startsWith("712", i)) "712" else text.substring(i, minOf(i + 2, text.length))
                i += ai.length
                val fixed = when (ai) {
                    "01" -> 14
                    "11", "12", "13", "15", "16", "17" -> 6
                    "10", "21", "712", "30", "37" -> 0
                    else -> break
                }
                val end = if (fixed > 0) i + fixed else text.indexOf('\u001d', i).let { if (it < 0) text.length else it }
                if (end > text.length) return null
                values[ai] = text.substring(i, end)
                i = end
            }
        } else return null
        val gtin = values["01"]?.takeIf { it.length == 14 && validGtin(it) } ?: return null
        val date = values["17"]?.let { date(it, false) } ?: if (!values.containsKey("17")) values["15"]?.let { date(it, true) } else null
        val cn = values["712"]?.takeIf { it.length in 6..7 && it.all(Char::isDigit) }?.take(6)
        return Data(gtin, date, cn)
    }

    private fun date(value: String, allowMonthOnly: Boolean): Long? {
        if (value.length != 6 || !value.all { it in '0'..'9' }) return null
        val yy = value.take(2).toInt()
        val current = Calendar.getInstance().get(Calendar.YEAR)
        val year = (current - 49) + Math.floorMod(yy - (current - 49), 100)
        val month = value.substring(2, 4).toInt() - 1
        val day = value.takeLast(2).toInt()
        if (month !in 0..11 || (day == 0 && !allowMonthOnly)) return null
        return runCatching {
            Calendar.getInstance().apply {
                clear()
                isLenient = false
                set(year, month, if (day == 0) 1 else day, 12, 0)
                if (day == 0) set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
            }.timeInMillis
        }.getOrNull()
    }

    fun keys(raw: String): List<String> {
        val compact = raw.trim().replace(Regex("\\s+"), "")
        val gtin = parse(raw)?.gtin ?: compact
        val code = if (gtin.length == 11 && validGtin("0$gtin")) "0$gtin" else gtin
        if (!validGtin(code)) return emptyList()
        if (code.length == 8) return listOf(code)
        val padded = code.padStart(14, '0')
        return (listOf(code) + (12..14).filter { padded.dropLast(it).all { c -> c == '0' } }
            .map { padded.takeLast(it) }).distinct()
    }

    fun identity(raw: String): String = keys(raw).minByOrNull { it.length } ?: raw.trim()
}
