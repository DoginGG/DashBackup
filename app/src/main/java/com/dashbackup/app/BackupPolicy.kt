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

internal data class RecordingRange(val from: java.time.LocalDate?, val to: java.time.LocalDate?, val kind: RecordingKind = RecordingKind.ALL, val skipRemoved: Boolean = false, val filters: RecordingFilters = RecordingFilters()) {
    init { require((from == null && to == null) || (from != null && to != null && !from.isAfter(to))) }
    val isAll: Boolean get() = from == null && kind == RecordingKind.ALL && filters.isAll
    val label: String get() = (if (from == null) "Wszystkie daty" else if (from == to) "$from" else "$from – $to") + " • " + (if (filters.isAll) kind.label else filters.label)
    fun includes(name: String, modified: Long): Boolean {
        val first = from ?: return true
        val last = to ?: return true
        val date = filenameTime(name)?.toLocalDate() ?: java.time.Instant.ofEpochMilli(modified).atZone(ZoneId.systemDefault()).toLocalDate()
        return !date.isBefore(first) && !date.isAfter(last)
    }
    fun accepts(relative: String, video: Boolean): Boolean =
        if (!video) kind == RecordingKind.ALL && filters.isAll
        else classifyRecording(relative).let { it.matches(kind) && filters.matches(it) }
    companion object { val ALL = RecordingRange(null, null) }
}

internal enum class RecordingKind(val label: String) {
    ALL("Wszystkie"), FRONT("Przednia"), REAR("Tylna"), INSIDE("Wewnętrzna"), PARKING("Parkingowe"), PROTECTED("Awaryjne / zabezpieczone"), UNKNOWN("Pozostałe")
}
internal data class RecordingCategory(val camera: String?, val parking: Boolean, val protected: Boolean) {
    fun matches(kind: RecordingKind): Boolean = when (kind) {
        RecordingKind.ALL -> true
        RecordingKind.FRONT -> camera == "F"
        RecordingKind.REAR -> camera == "R"
        RecordingKind.INSIDE -> camera == "I"
        RecordingKind.PARKING -> parking
        RecordingKind.PROTECTED -> protected
        RecordingKind.UNKNOWN -> camera == null && !parking && !protected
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

internal enum class CameraChoice(val label: String) {
    FRONT("Przednia"), REAR("Tylna"), INSIDE("Wewnętrzna"), OTHER("Nieznana")
}
internal enum class ModeChoice(val label: String) {
    NORMAL("Normalne"), PARKING("Parkingowe"), EVENT("Awaryjne / zabezpieczone")
}
internal data class RecordingFilters(
    val cameras: Set<CameraChoice> = CameraChoice.entries.toSet(),
    val modes: Set<ModeChoice> = ModeChoice.entries.toSet()
) {
    val isAll get() = cameras.size == CameraChoice.entries.size && modes.size == ModeChoice.entries.size
    val valid get() = cameras.isNotEmpty() && modes.isNotEmpty()
    val label get() = cameras.joinToString { it.label } + " / " + modes.joinToString { it.label }
    fun matches(category: RecordingCategory): Boolean {
        val camera = when (category.camera) {
            "F" -> CameraChoice.FRONT
            "R" -> CameraChoice.REAR
            "I" -> CameraChoice.INSIDE
            else -> CameraChoice.OTHER
        }
        val mode = when {
            category.protected -> ModeChoice.EVENT
            category.parking -> ModeChoice.PARKING
            else -> ModeChoice.NORMAL
        }
        return camera in cameras && mode in modes
    }
}
internal enum class CopyTarget { SD, PHONE }
internal fun chooseTarget(size: Long, sdFree: Long, phoneFree: Long, sdReserve: Long, phoneReserve: Long): CopyTarget? =
    when {
        fitsInStorage(size, sdFree, sdReserve) -> CopyTarget.SD
        fitsInStorage(size, phoneFree, phoneReserve) -> CopyTarget.PHONE
        else -> null
    }
