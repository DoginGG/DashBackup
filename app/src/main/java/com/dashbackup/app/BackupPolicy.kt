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

internal data class RecordingRange(val from: java.time.LocalDate?, val to: java.time.LocalDate?, val kind: RecordingKind = RecordingKind.ALL, val skipRemoved: Boolean = false) {
    init { require((from == null && to == null) || (from != null && to != null && !from.isAfter(to))) }
    val isAll: Boolean get() = from == null && kind == RecordingKind.ALL
    val label: String get() = (if (from == null) "Wszystkie daty" else if (from == to) "$from" else "$from – $to") + " • " + kind.label
    fun includes(name: String, modified: Long): Boolean {
        val first = from ?: return true
        val last = to ?: return true
        val date = filenameTime(name)?.toLocalDate() ?: java.time.Instant.ofEpochMilli(modified).atZone(ZoneId.systemDefault()).toLocalDate()
        return !date.isBefore(first) && !date.isAfter(last)
    }
    companion object { val ALL = RecordingRange(null, null) }
}

internal enum class RecordingKind(val label: String) {
    ALL("Wszystkie"), FRONT("Przednia"), REAR("Tylna"), PARKING("Parkingowe"), PROTECTED("Awaryjne / zabezpieczone"), UNKNOWN("Pozostałe")
}
internal data class RecordingCategory(val camera: String?, val parking: Boolean, val protected: Boolean) {
    fun matches(kind: RecordingKind): Boolean = when (kind) {
        RecordingKind.ALL -> true
        RecordingKind.FRONT -> camera == "F"
        RecordingKind.REAR -> camera == "R"
        RecordingKind.PARKING -> parking
        RecordingKind.PROTECTED -> protected
        RecordingKind.UNKNOWN -> camera != "F" && camera != "R" && !parking && !protected
    }
}
private val categoryName = Regex("^\\d{4}_\\d{4}_\\d{6}_(?:\\d+)?(P?)([FRI])\\.[^.]+$", RegexOption.IGNORE_CASE)
internal fun classifyRecording(relative: String): RecordingCategory {
    val parts = relative.replace('\\', '/').split('/')
    val match = categoryName.matchEntire(parts.last())
    return RecordingCategory(match?.groupValues?.get(2)?.uppercase(Locale.ROOT),
        parts.dropLast(1).any { it.equals("Parking", true) } || match?.groupValues?.get(1)?.equals("P", true) == true,
        parts.dropLast(1).any { it.equals("RO", true) || it.equals("Emergency", true) || it.equals("Event", true) })
}
