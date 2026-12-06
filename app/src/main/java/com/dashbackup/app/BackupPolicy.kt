package com.dashbackup.app

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

enum class CopyOrder(val label: String) { OLDEST("Najstarsze najpierw"), NEWEST("Najnowsze najpierw") }
internal class StorageLimit : java.io.IOException("Osiągnięto rezerwę pamięci")
internal fun fitsInStorage(size: Long, free: Long, reserve: Long): Boolean =
    size >= 0 && reserve >= 0 && free >= reserve && size <= free - reserve
internal fun fittingPrefix(sizes: List<Long>, free: Long, reserve: Long): Int {
    var remaining = free
    var count = 0
    for (size in sizes) {
        if (!fitsInStorage(size, remaining, reserve)) break
        remaining -= size
        count++
    }
    return count
}
private val nameTimestamp = Regex("^(\\d{4}_\\d{4}_\\d{6})(?:_|\\.)")
private val timestampParser = DateTimeFormatter.ofPattern("uuuu_MMdd_HHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
internal fun filenameTime(name: String): LocalDateTime? = nameTimestamp.find(name)?.groupValues?.get(1)?.let {
    runCatching { LocalDateTime.parse(it, timestampParser) }.getOrNull()
}
internal fun recordingTime(name: String, modified: Long): Long = filenameTime(name)?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: modified
