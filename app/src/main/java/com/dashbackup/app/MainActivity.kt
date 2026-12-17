package com.dashbackup.app

import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.util.Size
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.hardware.usb.UsbManager
import java.util.concurrent.atomic.AtomicBoolean
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.VibrationAttributes
import android.media.AudioAttributes
import android.util.Log
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.Settings
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.core.content.FileProvider
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale

private val Blue = Color(0xFF60A5FA)
private val Green = Color(0xFF4ADE80)
private val Red = Color(0xFFF87171)

class DashBackupFileProvider : FileProvider()

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Blue, background = Color(0xFF10141C),
                surface = Color(0xFF181E28),
                onPrimary = Color(0xFF082344),
                primaryContainer = Color(0xFF23436A), onPrimaryContainer = Color(0xFFD8E9FF),
                secondary = Blue, onSecondary = Color(0xFF082344),
                secondaryContainer = Color(0xFF23436A), onSecondaryContainer = Color(0xFFD8E9FF),
                tertiary = Blue, onTertiary = Color(0xFF082344),
                tertiaryContainer = Color(0xFF23436A), onTertiaryContainer = Color(0xFFD8E9FF),
                surfaceVariant = Color(0xFF202631), onSurfaceVariant = Color(0xFFBFC8D6),
                surfaceContainer = Color(0xFF202631), surfaceContainerHigh = Color(0xFF272F3C),
                outline = Color(0xFF8492A6), outlineVariant = Color(0xFF394353)
            )) { DashBackupScreen(this) }
        }
    }
}

internal data class CardInfo(
    val name: String, val path: String, val total: Long, val free: Long,
    val readable: Boolean, val uuid: String?, val viofoLayout: Boolean
) {
    val key: String get() = "$path|${uuid.orEmpty()}"
    val archiveId: String? get() = uuid?.takeIf { it.matches(Regex("[A-Za-z0-9_-]+")) }
}

private enum class VerifyMode(val label: String, val description: String) {
    ULTRA("Ultraszybki", "Metadane i rejestr zweryfikowanych kopii"),
    FAST("Szybki", "Metadane i próbki zawartości"),
    FULL("Pełny", "Porównanie SHA-256 całych plików")
}

private val videoExtensions = setOf("mp4", "mov", "avi", "mkv", "ts", "mts", "m2ts", "m4v", "webm", "3gp", "3g2", "mpg", "mpeg", "wmv", "asf", "flv", "vob", "mjpeg", "h264", "h265", "hevc", "dav")
internal fun isVideo(file: File): Boolean = file.extension.lowercase(Locale.ROOT) in videoExtensions

private enum class BackupScope(val label: String, val description: String) {
    VIOFO("VIOFO", "Cały folder DCIM. Wymaga DCIM/Movie."),
    VIDEOS("Wszystkie nagrania", "Pliki wideo ze wszystkich folderów karty."),
    ALL("Cała karta", "Wszystkie dostępne pliki i foldery, także zdjęcia i dane GPS.");

    fun accepts(card: CardInfo): Boolean = card.readable && card.archiveId != null && (this != VIOFO || card.viofoLayout)
    fun source(root: File): File = if (this == VIOFO) File(root, "DCIM") else root
    fun destination(root: File): File = if (this == VIOFO) File(root, "DCIM") else root
    fun includes(file: File): Boolean = this != VIDEOS || isVideo(file)
}

private fun detectCards(context: Context): List<CardInfo> {
    val manager = context.getSystemService(StorageManager::class.java)
    return manager.storageVolumes.mapNotNull { volume ->
        if (volume.isPrimary || !volume.isRemovable ||
            volume.state !in listOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)) return@mapNotNull null
        val dir = volume.directory ?: return@mapNotNull null
        val readable = dir.list() != null
        val dcim = File(dir, "DCIM")
        val movie = File(dcim, "Movie")
        CardInfo(volume.getDescription(context), dir.absolutePath, dir.totalSpace, dir.freeSpace,
            readable, volume.uuid, readable && dcim.isDirectory && movie.isDirectory && movie.list() != null)
    }
}

internal fun isCardMounted(context: Context, card: CardInfo): Boolean {
    val manager = context.getSystemService(StorageManager::class.java)
    return manager.storageVolumes.any { volume ->
        !volume.isPrimary && volume.isRemovable && volume.uuid == card.uuid &&
            volume.directory?.absolutePath == card.path &&
            volume.state in listOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)
    }
}

private data class BackupState(
    val phase: String = "idle",
    val message: String = "",
    val done: Long = 0,
    val total: Long = 0,
    val copied: Int = 0,
    val skipped: Int = 0,
    val speed: Double = 0.0,
    val eta: Long? = null,
    val elapsedMs: Long = 0,
    val currentSpeed: Double = 0.0,
    val committedBytes: Long = 0L,
    val scannedFiles: Int = 0,
    val cachedSkipped: Int = 0,
    val modeLabel: String = "",
    val scopeLabel: String = "VIOFO",
    val remainingFiles: Int = 0,
    val remainingBytes: Long = 0L
)

private data class HistoryItem(
    val timestamp: Long, val source: String, val mode: String,
    val result: String, val copied: Int, val skipped: Int,
    val bytes: Long, val elapsedMs: Long, val message: String
)

private fun readHistory(prefs: SharedPreferences): List<HistoryItem> = try {
    val array = JSONArray(prefs.getString("history_v1", "[]") ?: "[]")
    (0 until array.length()).map { i ->
        val row = array.getJSONObject(i)
        HistoryItem(row.getLong("timestamp"), row.getString("source"),
            row.getString("mode"), row.getString("result"), row.getInt("copied"),
            row.getInt("skipped"), row.getLong("bytes"), row.getLong("elapsedMs"),
            row.optString("message"))
    }
} catch (_: Exception) { emptyList() }

private fun saveHistory(prefs: SharedPreferences, entries: List<HistoryItem>) {
    val array = JSONArray()
    entries.take(50).forEach { row ->
        array.put(JSONObject().apply {
            put("timestamp", row.timestamp); put("source", row.source)
            put("mode", row.mode); put("result", row.result)
            put("copied", row.copied); put("skipped", row.skipped)
            put("bytes", row.bytes); put("elapsedMs", row.elapsedMs)
            put("message", row.message)
        })
    }
    prefs.edit().putString("history_v1", array.toString()).apply()
}

private fun duration(ms: Long): String {
    if (ms < 1000) return "${ms.coerceAtLeast(0)} ms"
    val sec = ms / 1000
    return if (sec < 60) "$sec s" else "${sec / 60} min ${sec % 60} s"
}

private suspend fun signalSuccess(context: Context, sound: Boolean, vibration: Boolean) {
    if (vibration) runCatching {
        @Suppress("DEPRECATION")
        val vibrator = if (Build.VERSION.SDK_INT >= 31)
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        else context.getSystemService(Vibrator::class.java)
        Log.i("DashBackupVibration", "hasVibrator=${vibrator.hasVibrator()}, amplitudeControl=${vibrator.hasAmplitudeControl()}")
        if (vibrator.hasVibrator()) {
            val timings = longArrayOf(0, 450, 180, 650)
            val effect = if (vibrator.hasAmplitudeControl()) {
                VibrationEffect.createWaveform(timings, intArrayOf(0, 255, 0, 255), -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                val attributes = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                    .build()
                vibrator.vibrate(effect, attributes)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .build())
            }
            Log.i("DashBackupVibration", "Vibration requested")
        }
    }.onFailure { Log.e("DashBackupVibration", "Vibration failed", it) }
    if (sound) {
        val tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 75) }.getOrNull()
        if (tone != null) try {
            runCatching { tone.startTone(ToneGenerator.TONE_PROP_ACK, 250) }
            delay(350)
        } finally { tone.release() }
    }
}

private data class CopyItem(val source: File, val destination: File, val size: Long, val modified: Long)

// Metadata and samples are heuristics, not proof of full equality.
private fun cacheKey(source: File, destination: File): String {
    val bytes = (source.absolutePath + "\u0000" + destination.absolutePath).toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
}

private fun ByteArray.toHex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

private suspend fun sampleHash(file: File, size: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val sample = 64 * 1024
    val buffer = ByteArray(sample)
    RandomAccessFile(file, "r").use { input ->
        check(input.length() == size) { "Plik zmienił rozmiar: ${file.name}" }
        val offsets = listOf(0L, ((size - sample) / 2).coerceAtLeast(0L), (size - sample).coerceAtLeast(0L)).distinct()
        for (offset in offsets) {
            currentCoroutineContext().ensureActive()
            input.seek(offset)
            val count = minOf(sample.toLong(), size - offset).toInt()
            input.readFully(buffer, 0, count)
            digest.update(buffer, 0, count)
        }
        check(input.length() == size) { "Plik zmienił rozmiar: ${file.name}" }
    }
    return digest.digest().toHex()
}

private suspend fun signature(file: File): String? {
    val size = file.length()
    val modified = file.lastModified()
    if (!file.isFile || modified <= 0L) return null
    val sample = sampleHash(file, size)
    check(file.isFile && file.length() == size && file.lastModified() == modified) { "Plik zmienił się podczas odczytu: ${file.name}" }
    return "$size:$modified:$sample"
}

private fun metadata(file: File): String? {
    if (!file.isFile) return null
    val modified = file.lastModified()
    if (modified <= 0L) return null
    return "${file.length()}:$modified"
}

private suspend fun rememberVerified(cache: SharedPreferences, source: File, destination: File, size: Long, modified: Long) {
    // The full content has already been compared; sample the local copy only.
    val src = metadata(source) ?: return
    val dst = signature(destination) ?: return
    if (src != "$size:$modified" || metadata(source) != src || destination.length() != size) return
    val sample = dst.substringAfterLast(':')
    cache.edit().putString(cacheKey(source, destination), "$src:$sample|$dst").apply()
}

private suspend fun matchesVerified(cache: SharedPreferences, source: File, destination: File, mode: VerifyMode): Boolean {
    if (mode == VerifyMode.FULL) return false
    val record = cache.getString(cacheKey(source, destination), null) ?: return false
    val parts = record.split('|')
    if (parts.size != 2) return false
    val srcMeta = metadata(source) ?: return false
    val dstMeta = metadata(destination) ?: return false
    if (parts[0].substringBeforeLast(':') != srcMeta || parts[1].substringBeforeLast(':') != dstMeta) return false
    if (mode == VerifyMode.ULTRA) return true
    return signature(source) == parts[0] && signature(destination) == parts[1]
}

@Suppress("DEPRECATION")
private fun testRoot() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "DashBackup")

private const val DEFAULT_ARCHIVE = "DashBackup/VIOFO"

// Archive folders stay in public Documents on the primary internal storage.
@Suppress("DEPRECATION")
internal fun archiveRoot(relative: String): File {
    val path = relative.trim()
    val parts = path.split('/')
    require(parts.isNotEmpty() && parts.all { it.isNotBlank() && it != "." && it != ".." && it.none { c -> c == '\\' || c == ':' || c.code < 32 } }) {
        "Podaj ścieżkę względną w Documents, np. DashBackup/VIOFO."
    }
    val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).canonicalFile
    val requested = File(documents, path)
    val root = requested.canonicalFile
    require(root.toPath().startsWith(documents.toPath()) && root != documents) { "Wybierz podfolder Documents." }
    require(root == requested.absoluteFile) { "Folder nie może prowadzić przez dowiązanie." }
    for (name in listOf("TestCard", "Backup")) {
        val test = File(testRoot(), name).canonicalFile.toPath()
        require(!root.toPath().startsWith(test) && !test.startsWith(root.toPath())) { "Archiwum VIOFO musi być oddzielone od folderów testowych." }
    }
    require(!root.exists() || root.isDirectory) { "Podana ścieżka nie jest folderem." }
    return root
}

private enum class ArchiveFilter(val label: String) {
    ALL("Wszystkie"), FRONT("Przód"), REAR("Tył"), INSIDE("Wnętrze"), PARKING("Parkingowe"), PROTECTED("Zabezpieczone"), PHOTOS("Zdjęcia")
}

private data class ArchiveEntry(val file: File, val relative: String, val size: Long, val modified: Long, val camera: String?, val parking: Boolean, val protected: Boolean, val photo: Boolean)

private const val STAGING = ".dashbackup-staging"
private fun isTemporary(file: File): Boolean = file.name == STAGING ||
    (file.name.startsWith(".dashbackup-") && file.extension == "part")

private suspend fun listArchive(root: File, test: Boolean): List<ArchiveEntry> {
    if (!root.exists()) return emptyList()
    val files = if (test) scanFiles(root, archive = true) else {
        val cards = root.listFiles() ?: error("Brak dostępu do archiwum")
        cards.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) && it.name.matches(Regex("[A-Za-z0-9_-]+")) }
            .flatMap { card -> scanFiles(card, archive = true) }
    }
    return files.filterNot { isTemporary(it) }.map { file ->
        val relative = file.relativeTo(root).invariantSeparatorsPath
        val parts = relative.split('/')
        // A conflict suffix added during backup does not change camera identity.
        val originalName = file.name.replace(Regex(" \\(\\d+\\)(?=\\.[^.]+$)"), "")
        val camera = viofoName.matchEntire(originalName)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        ArchiveEntry(file, relative, file.length(), file.lastModified(), camera,
            parts.any { it.equals("Parking", true) } || (camera != null && originalName.substringBeforeLast('.').endsWith("P$camera", true)),
            parts.any { it.equals("RO", true) }, file.extension.lowercase(Locale.ROOT) in listOf("jpg", "jpeg", "png"))
    }.sortedWith(compareByDescending<ArchiveEntry> { it.modified }.thenByDescending { it.relative })
}

private fun ArchiveEntry.matches(filter: ArchiveFilter): Boolean = when (filter) {
    ArchiveFilter.ALL -> true
    ArchiveFilter.FRONT -> camera == "F"
    ArchiveFilter.REAR -> camera == "R"
    ArchiveFilter.INSIDE -> camera == "I"
    ArchiveFilter.PARKING -> parking
    ArchiveFilter.PROTECTED -> protected
    ArchiveFilter.PHOTOS -> photo
}

private fun openArchiveFile(context: Context, file: File) {
    check(file.isFile) { "Plik nie jest już dostępny." }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Otwórz nagranie"))
}

private fun ensureDirectory(dir: File) {
    check(dir.isDirectory || dir.mkdirs()) { "Nie można utworzyć folderu: ${dir.name}" }
}

internal suspend fun sha256(file: File, checkSource: () -> Unit = {}): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1024 * 1024)
    file.inputStream().use { input ->
        while (true) {
            currentCoroutineContext().ensureActive()
            checkSource()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest()
}

internal suspend fun scanFiles(root: File, archive: Boolean = false, checkSource: () -> Unit = {},
                              include: (File) -> Boolean = { true }, directories: MutableList<File>? = null): List<File> {
    val result = mutableListOf<File>()
    val pending = ArrayDeque<File>()
    pending.add(root)
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        checkSource()
        val dir = pending.removeLast()
        val children = dir.listFiles() ?: error("Brak dostępu do folderu: ${dir.relativeTo(root).invariantSeparatorsPath.ifEmpty { root.name }}")
        for (file in children.sortedBy { it.name }) {
            checkSource()
            if (archive && isTemporary(file)) continue
            if (Files.isSymbolicLink(file.toPath())) error("Nieobsługiwane dowiązanie: ${file.name}")
            if (file.isDirectory) {
                directories?.add(file)
                pending.add(file)
            } else if (file.isFile) {
                if (include(file)) result.add(file)
            }
            else error("Nie można odczytać: ${file.name}")
        }
    }
    return result
}

private fun priority(file: File, root: File): Int {
    val parts = file.relativeTo(root).invariantSeparatorsPath.split('/')
    return when {
        parts.any { it.equals("RO", true) } -> 0
        parts.any { it.equals("Movie", true) } && parts.none { it.equals("Parking", true) } -> 1
        parts.any { it.equals("Parking", true) } -> 2
        else -> 3
    }
}

private val viofoName = Regex("^\\d{4}_\\d{4}_\\d{6}_(?:\\d{5})?P?([FRI])\\.MP4$", RegexOption.IGNORE_CASE)

private fun recordingLabel(file: File, source: File): String {
    val category = when (priority(file, source)) {
        0 -> "Zabezpieczone"
        1 -> "Nagranie z jazdy"
        2 -> "Parkingowe"
        else -> if (isVideo(file)) "Nagranie" else if (file.extension.lowercase() in listOf("jpg", "jpeg", "png")) "Zdjęcie" else "Plik"
    }
    val camera = when (viofoName.matchEntire(file.name)?.groupValues?.get(1)?.uppercase()) {
        "F" -> "przód"
        "R" -> "tył"
        "I" -> "wnętrze"
        else -> null
    }
    return listOfNotNull(category, camera, file.name).joinToString(" • ")
}

private class SourceDisconnected : java.io.IOException("Karta została odłączona lub przestała być dostępna.")

private suspend fun runBackup(source: File, destination: File, cache: SharedPreferences, mode: VerifyMode,
                              sourceAvailable: () -> Boolean, backupScope: BackupScope? = null,
                              reserveBytes: Long, order: CopyOrder, dateRange: RecordingRange, report: suspend (BackupState) -> Unit) {
    val sessionStarted = SystemClock.elapsedRealtime()
    var lastMountCheck = -1000L
    fun checkMounted(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (force || now - lastMountCheck >= 250L) {
            if (!sourceAvailable() || !source.isDirectory) throw SourceDisconnected()
            lastMountCheck = now
        }
    }
    checkMounted(true)
    check(!Files.isSymbolicLink(source.toPath())) { "Brak dostępu do źródła." }
    check(!destination.canonicalFile.toPath().startsWith(source.canonicalFile.toPath()) &&
          !source.canonicalFile.toPath().startsWith(destination.canonicalFile.toPath())) { "Foldery kopii muszą być rozłączne." }
    ensureDirectory(destination)
    report(BackupState("scanning", "Sprawdzanie plików…", modeLabel = mode.label))
    val directories = if (backupScope == BackupScope.ALL && dateRange.isAll) mutableListOf<File>() else null
    val files = scanFiles(source, checkSource = { checkMounted() },
        include = { (backupScope?.includes(it) ?: true) && dateRange.includes(it.name, it.lastModified()) &&
            dateRange.accepts(it.relativeTo(source).invariantSeparatorsPath, isVideo(it)) }, directories = directories)
        .sortedWith(compareBy<File> { if (order == CopyOrder.OLDEST) recordingTime(it.name, it.lastModified()) else -recordingTime(it.name, it.lastModified()) }.thenBy { priority(it, source) }.thenBy { it.relativeTo(source).invariantSeparatorsPath })
    // Never let an input path collide with a reserved work directory or file.
    check((files + directories.orEmpty()).none { entry ->
        entry.relativeTo(source).invariantSeparatorsPath.split('/').any { name -> isTemporary(File(name)) }
    }) { "Źródło zawiera zastrzeżoną nazwę roboczą DashBackup." }
    // Preserve empty directories in whole-card mode, without touching source.
    directories?.forEach { dir ->
        currentCoroutineContext().ensureActive()
        checkMounted()
        val target = File(destination, dir.relativeTo(source).path)
        check(target.canonicalFile == target.absoluteFile && target.canonicalFile.toPath().startsWith(destination.canonicalFile.toPath())) { "Nieprawidłowy folder docelowy." }
        ensureDirectory(target)
    }
    val staging = File(destination, STAGING)
    check(!Files.isSymbolicLink(staging.toPath())) { "Nieprawidłowy folder roboczy." }
    ensureDirectory(staging)
    check(staging.canonicalFile.parentFile == destination.canonicalFile) { "Nieprawidłowy folder roboczy." }
    val noMedia = File(staging, ".nomedia")
    check(!Files.isSymbolicLink(noMedia.toPath())) { "Nieprawidłowy plik roboczy." }
    if (!noMedia.exists()) check(noMedia.createNewFile()) { "Nie można zabezpieczyć folderu roboczego." }
    // Only files created by this staging implementation are eligible for cleanup.
    staging.listFiles()?.filter { it.name.matches(Regex("^\\.dashbackup--?[0-9]+\\.part$")) && it.isFile && !Files.isSymbolicLink(it.toPath()) }?.forEach { it.delete() }
    var scanned = 0
    var lastScanReport = 0L
    val plan = mutableListOf<CopyItem>()
    val reserved = mutableSetOf<String>()
    var skipped = 0
    var fastSkipped = 0
    for (file in files) {
        currentCoroutineContext().ensureActive()
        checkMounted()
        val relative = file.relativeTo(source).path
        val original = File(destination, relative)
        val parent = original.parentFile ?: error("Nieprawidłowa ścieżka")
        check(parent.canonicalFile == parent.absoluteFile && parent.canonicalFile.toPath().startsWith(destination.canonicalFile.toPath())) { "Nieprawidłowy folder docelowy." }
        ensureDirectory(parent)
        val size = file.length()
        val modified = file.lastModified()
        var sourceHash: ByteArray? = null
        // Explicit opt-in: compare full source hash against verified historical copy.
        val historicalHash = ledgerHash(cache, file)
        val known = if (dateRange.skipRemoved) historicalHash else null
        if (known != null) {
            sourceHash = sha256(file) { checkMounted() }
            check(file.length() == size && file.lastModified() == modified) { "Plik zmienił się podczas weryfikacji rejestru." }
            if (sourceHash.toHex() == known) {
                skipped++
                scanned++
                val now = SystemClock.elapsedRealtime()
                if (now - lastScanReport >= 150 || scanned == files.size) {
                    report(BackupState("scanning", "Sprawdzono $scanned / ${files.size}", skipped = skipped,
                        elapsedMs = now - sessionStarted, scannedFiles = scanned, cachedSkipped = fastSkipped, modeLabel = mode.label))
                    lastScanReport = now
                }
                continue
            }
        }
        var index = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val suffix = if (index == 0) "" else " ($index)"
            val name = if (index == 0) original.name else if (original.extension.isEmpty()) original.name + suffix else original.nameWithoutExtension + suffix + "." + original.extension
            val candidate = File(parent, name)
            if (candidate.absolutePath in reserved || Files.isSymbolicLink(candidate.toPath())) { index++; continue }
            if (!candidate.exists()) {
                reserved.add(candidate.absolutePath)
                plan.add(CopyItem(file, candidate, size, modified))
                break
            }
            if (candidate.isFile && candidate.length() == size) {
                if (historicalHash != null && matchesVerified(cache, file, candidate, mode)) {
                    check(file.isFile && file.length() == size && file.lastModified() == modified) { "Plik zmienił się podczas sprawdzania: ${file.name}" }
                    fastSkipped++
                    skipped++
                    break
                }
                val candidateModified = candidate.lastModified()
                if (sourceHash == null) sourceHash = sha256(file) { checkMounted() }
                val candidateHash = sha256(candidate) { checkMounted() }
                check(file.length() == size && file.lastModified() == modified && candidate.length() == size && candidate.lastModified() == candidateModified) { "Plik zmienił się podczas sprawdzania: ${file.name}" }
                if (sourceHash!!.contentEquals(candidateHash)) {
                    rememberVerified(cache, file, candidate, size, modified)
                    rememberLedger(cache, file, size, modified, sourceHash!!, candidate)
                    skipped++
                    break
                }
            }
            index++
        }
        scanned++
        val now = SystemClock.elapsedRealtime()
        if (now - lastScanReport >= 150 || scanned == files.size) {
            report(BackupState("scanning", "Sprawdzono $scanned / ${files.size}", skipped = skipped,
                elapsedMs = now - sessionStarted, scannedFiles = scanned, cachedSkipped = fastSkipped, modeLabel = mode.label))
            lastScanReport = now
        }
    }
    checkMounted(true)
    val allBytes = plan.sumOf { it.size }
    val count = fittingPrefix(plan.map { it.size }, destination.usableSpace, reserveBytes)
    val selectedPlan = plan.take(count)
    val total = selectedPlan.sumOf { it.size }
    var done = 0L
    var copied = 0
    var committedBytes = 0L
    val started = SystemClock.elapsedRealtime()
    var lastReport = 0L
    var sampleTime = started
    var sampleBytes = 0L
    var recentSpeed = 0.0
    val buffer = ByteArray(1024 * 1024)
    suspend fun progress(phase: String, message: String) {
        val now = SystemClock.elapsedRealtime()
        val seconds = ((now - started) / 1000.0).coerceAtLeast(0.001)
        val speed = done / seconds
        val window = now - sampleTime
        if (window >= 250) {
            recentSpeed = (done - sampleBytes) * 1000.0 / window
            sampleBytes = done
            sampleTime = now
        }
        val eta = if (speed > 0) ((total - done).coerceAtLeast(0) / speed).toLong() else null
        report(BackupState(phase, message, done, total, copied, skipped, speed, eta,
            now - sessionStarted, recentSpeed, committedBytes, scanned, fastSkipped, mode.label,
            remainingFiles = plan.size - copied, remainingBytes = allBytes - committedBytes))
    }
    for (item in selectedPlan) {
        currentCoroutineContext().ensureActive()
        checkMounted(true)
        if (!fitsInStorage(item.size, destination.usableSpace, reserveBytes)) break
        val temporary = File.createTempFile(".dashbackup-", ".part", staging)
        val digest = MessageDigest.getInstance("SHA-256")
        var fileBytes = 0L
        try {
            progress("copying", recordingLabel(item.source, source))
            item.source.inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        checkMounted()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (!fitsInStorage(count.toLong(), destination.usableSpace, reserveBytes)) throw StorageLimit()
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        fileBytes += count
                        done += count
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReport >= 150) { progress("copying", recordingLabel(item.source, source)); lastReport = now }
                    }
                    output.fd.sync()
                }
            }
            check(fileBytes == item.size && temporary.length() == item.size && item.source.length() == item.size && item.source.lastModified() == item.modified) { "Rozmiar pliku uległ zmianie: ${item.source.name}" }
            progress("verifying", recordingLabel(item.source, source))
            val verifiedHash = digest.digest()
            check(verifiedHash.contentEquals(sha256(temporary) { checkMounted() })) { "Błąd weryfikacji: ${item.source.name}" }
            currentCoroutineContext().ensureActive()
            checkMounted(true)
            check(item.source.isFile && item.source.length() == item.size && item.source.lastModified() == item.modified) { "Plik zmienił się podczas weryfikacji: ${item.source.name}" }
            Files.move(temporary.toPath(), item.destination.toPath())
            copied++
            committedBytes += item.size
            // Once moved, the file is complete; report/cache it even if cancellation arrives now.
            withContext(NonCancellable) {
                progress("copying", recordingLabel(item.source, source))
                rememberVerified(cache, item.source, item.destination, item.size, item.modified)
                rememberLedger(cache, item.source, item.size, item.modified, verifiedHash, item.destination)
            }
        } catch (e: java.io.IOException) {
            // A concurrent write may consume the remaining space between check and write.
            if (e is StorageLimit || (! (e is SourceDisconnected) && !fitsInStorage((item.size - fileBytes).coerceAtLeast(1L), destination.usableSpace, reserveBytes))) {
                checkMounted(true)
                done = committedBytes
                break
            }
            throw e
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }
    currentCoroutineContext().ensureActive()
    checkMounted(true)
    val partial = copied < plan.size
    val summary = when {
        partial -> "Limit pamięci: zachowano kompletne kopie. Pozostało ${plan.size - copied} plików. Zwolnij miejsce i ponów backup."
        files.isEmpty() -> "Nie znaleziono plików."
        copied == 0 -> "Brak nowych plików do skopiowania."
        fastSkipped > 0 -> "Nowe kopie sprawdzone SHA-256. Pominięto z rejestru: $fastSkipped."
        else -> "Kopia zakończona i sprawdzona SHA-256."
    }
    val elapsed = SystemClock.elapsedRealtime() - sessionStarted
    report(BackupState(if (partial) "partial" else "success", summary, committedBytes, total, copied, skipped,
        if (done > 0) done * 1000.0 / elapsed.coerceAtLeast(1L) else 0.0,
        elapsedMs = elapsed, committedBytes = committedBytes, scannedFiles = scanned, cachedSkipped = fastSkipped, modeLabel = mode.label,
        remainingFiles = plan.size - copied, remainingBytes = allBytes - committedBytes))
}

private fun usbDiagnostics(context: Context): String {
    val lines = mutableListOf<String>()
    lines += "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • ${Build.MANUFACTURER} ${Build.MODEL}"
    lines += "Dostęp do wszystkich plików: ${if (Environment.isExternalStorageManager()) "tak" else "nie"}"
    lines += "USB host: ${context.packageManager.hasSystemFeature("android.hardware.usb.host")}"
    try {
        val usb = context.getSystemService(UsbManager::class.java)
        val devices = usb.deviceList.values.sortedBy { it.deviceName }
        lines += "Urządzenia USB: ${devices.size}"
        devices.forEach { dev ->
            lines += String.format(Locale.ROOT, "VID %04X / PID %04X • klasa %d • interfejsy %d", dev.vendorId, dev.productId, dev.deviceClass, dev.interfaceCount)
            lines += "Klasy interfejsów: " + (0 until dev.interfaceCount).joinToString { dev.getInterface(it).interfaceClass.toString() }
            lines += "Uprawnienie USB bezpośrednie: ${usb.hasPermission(dev)} (nie jest potrzebne do odczytu zamontowanej karty)"
        }
    } catch (e: Exception) { lines += "Błąd USB: ${e.localizedMessage}" }
    try {
        val manager = context.getSystemService(StorageManager::class.java)
        val volumes = manager.storageVolumes
        lines += "Woluminy Androida: ${volumes.size}"
        volumes.forEach { volume ->
            lines += "${volume.getDescription(context)} • ${volume.state}"
            lines += "Wymienna: ${volume.isRemovable} • główna: ${volume.isPrimary} • UUID: ${volume.uuid ?: "—"}"
            lines += "Ścieżka: ${volume.directory?.absolutePath ?: "—"}"
            if (volume.isRemovable && volume.state in listOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)) {
                val dir = volume.directory
                lines += "Odczyt katalogu: ${dir?.list() != null} • DCIM/Movie: ${dir?.let { File(it, "DCIM/Movie").isDirectory } == true}"
            }
        }
    } catch (e: Exception) { lines += "Błąd pamięci: ${e.localizedMessage}" }
    return lines.joinToString("\n")
}

@Composable
private fun MemoryStats(context: Context, label: String, total: Long, free: Long) {
    if (total <= 0L) { Text("$label: brak danych", fontSize = 12.sp); return }
    val available = free.coerceIn(0L, total)
    val used = total - available
    Text(label, fontWeight = FontWeight.Medium, fontSize = 13.sp)
    LinearProgressIndicator(progress = { (used.toDouble() / total).toFloat() }, modifier = Modifier.fillMaxWidth())
    Text("Pojemność: ${Formatter.formatFileSize(context, total)}", fontSize = 12.sp)
    Text("Zajęte: ${Formatter.formatFileSize(context, used)} • Wolne: ${Formatter.formatFileSize(context, available)}", fontSize = 12.sp)
}

@Composable
private fun UsbDialog(context: Context, close: () -> Unit) {
    var details by remember { mutableStateOf("Sprawdzanie…") }
    LaunchedEffect(Unit) {
        while (true) {
            details = withContext(Dispatchers.IO) { usbDiagnostics(context) }
            delay(1000)
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Diagnostyka USB") }, text = {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            Text("Podłącz czytnik, a potem kartę. Dane odświeżają się co sekundę. Zamknij diagnostykę, aby pozwolić na automatyczny backup.", fontSize = 12.sp, color = Color.Gray)
            Spacer(Modifier.height(12.dp))
            Text(details, fontSize = 12.sp)
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Zamknij") } }, dismissButton = {
        TextButton(onClick = { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("DashBackup USB", details)) }) { Text("Kopiuj raport") }
    })
}

@Composable
private fun DashBackupScreen(context: Context) {
    var permission by remember { mutableStateOf(Environment.isExternalStorageManager()) }
    var cards by remember { mutableStateOf(emptyList<CardInfo>()) }
    var detectionError by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf(BackupState()) }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val preferences = remember { context.getSharedPreferences("backup_settings", Context.MODE_PRIVATE) }
    val cache = remember { context.getSharedPreferences("verified_files_v1", Context.MODE_PRIVATE) }
    var mode by remember { mutableStateOf(VerifyMode.entries.firstOrNull { it.name == preferences.getString("mode_v5", null) } ?: VerifyMode.ULTRA) }
    var auto by remember { mutableStateOf(preferences.getBoolean("auto_v5", true)) }
    var backupScope by remember { mutableStateOf(BackupScope.entries.firstOrNull { it.name == preferences.getString("backup_scope_v92", null) } ?: BackupScope.VIOFO) }
    var reserveGb by remember { mutableIntStateOf(preferences.getInt("reserve_gb_v10", 10).coerceIn(1, 50)) }
    var copyOrder by remember { mutableStateOf(CopyOrder.entries.firstOrNull { it.name == preferences.getString("copy_order_v10", null) } ?: CopyOrder.OLDEST) }
    var showUpdates by remember { mutableStateOf(false) }
    var updateBusy by remember { mutableStateOf(false) }
    var updateRepo by remember { mutableStateOf(preferences.getString("update_repo_v10", "") ?: "") }
    var availableUpdate by remember { mutableStateOf<ReleaseUpdate?>(null) }
    var askDates by remember { mutableStateOf(preferences.getBoolean("ask_dates_v101", true)) }
    var dateCard by remember { mutableStateOf<CardInfo?>(null) }
    var showQuickHands by remember { mutableStateOf(false) }
    var previewRequest by remember { mutableStateOf<Pair<CardInfo, RecordingRange>?>(null) }
    var notifications by remember { mutableStateOf(preferences.getBoolean("notify_updates_v102", false)) }
    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && notifications) availableUpdate?.let { runCatching { notifyUpdate(context, it, preferences) } }
        if (!granted) {
            notifications = false
            preferences.edit().putBoolean("notify_updates_v102", false).apply()
        }
    }
    var diagnosticMessage by remember { mutableStateOf<String?>(null) }
    var pendingDateRequest by remember { mutableStateOf<Pair<CardInfo, RecordingRange>?>(null) }
    var lastRange by remember { mutableStateOf(RecordingRange.ALL) }
    var showSettings by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf<String?>(null) }
    var realSession by remember { mutableStateOf<String?>(null) }
    var lastWasTest by remember { mutableStateOf(false) }
    var sound by remember { mutableStateOf(preferences.getBoolean("sound_v6", true)) }
    var vibration by remember { mutableStateOf(preferences.getBoolean("vibration_v6", true)) }
    var showTest by remember { mutableStateOf(preferences.getBoolean("show_test_v6", false)) }
    var showHistory by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(readHistory(preferences)) }
    var phoneFree by remember { mutableStateOf<Long?>(null) }
    var phoneTotal by remember { mutableStateOf<Long?>(null) }
    var showUsb by remember { mutableStateOf(false) }
    val simulatedDisconnected = remember { AtomicBoolean(false) }
    val physicalDisconnected = remember { AtomicBoolean(false) }
    var activeCardUuid by remember { mutableStateOf<String?>(null) }
    var mountRevision by remember { mutableIntStateOf(0) }
    var simulationStopRequested by remember { mutableStateOf(false) }
    var clearHistoryMode by remember { mutableStateOf<String?>(null) }
    var showArchive by remember { mutableStateOf(false) }
    var showFolder by remember { mutableStateOf(false) }
    var archiveRelative by remember { mutableStateOf(preferences.getString("archive_path_v7", DEFAULT_ARCHIVE) ?: DEFAULT_ARCHIVE) }
    var folderDraft by remember { mutableStateOf(archiveRelative) }
    var folderError by remember { mutableStateOf<String?>(null) }
    var backupJob by remember { mutableStateOf<Job?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    var testingSignal by remember { mutableStateOf(false) }
    var pendingSimulation by remember { mutableStateOf(false) }
    var keepAwakeIdle by remember { mutableStateOf(preferences.getBoolean("keep_awake_idle_v9", false)) }
    val dialogsOpen = showQuickHands || previewRequest != null || dateCard != null || showUpdates || updateBusy || showHistory || showSettings || showArchive || showFolder || showUsb || clearHistoryMode != null
    DisposableEffect(running, keepAwakeIdle) {
        val window = (context as? ComponentActivity)?.window
        if (running || keepAwakeIdle) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // A real unmount event also invalidates a running session if the same card
    // is reinserted before the next periodic scan. Polling remains a fallback.
    DisposableEffect(context) {
        val manager = context.getSystemService(StorageManager::class.java)
        val callback = object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) {
                if (volume.isPrimary || !volume.isRemovable) return
                val uuid = volume.uuid
                if (volume.state !in listOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)) {
                    if (uuid != null && uuid == activeCardUuid) physicalDisconnected.set(true)
                    val removed = cards.filter { uuid != null && it.uuid == uuid }
                    if (removed.any { it.key == attempted }) attempted = null
                    if (removed.isNotEmpty()) cards = cards.filterNot { uuid != null && it.uuid == uuid }
                }
                mountRevision++
            }
        }
        val registered = runCatching { manager.registerStorageVolumeCallback(context.mainExecutor, callback) }
            .onFailure { Log.w("DashBackupUSB", "Storage callback unavailable; polling remains active", it) }.isSuccess
        onDispose { if (registered) runCatching { manager.unregisterStorageVolumeCallback(callback) }; Unit }
    }

    fun recordResult(card: CardInfo?, selectedMode: VerifyMode, result: String, state: BackupState) {
        history = (listOf(HistoryItem(System.currentTimeMillis(),
            if (card == null) "Symulacja" else "${state.scopeLabel} ${card.archiveId}",
            selectedMode.label, result, state.copied, state.skipped,
            state.committedBytes, state.elapsedMs, state.message)) + history).take(50)
        saveHistory(preferences, history)
    }

    fun chooseDates(card: CardInfo) {
        if (running || testingSignal || dialogsOpen || !permission || cards.size != 1 || !backupScope.accepts(card)) return
        attempted = card.key
        dateCard = card
    }

    fun startBackup(card: CardInfo? = null, dateRange: RecordingRange = RecordingRange.ALL) {
        if (running || testingSignal || dialogsOpen || !permission) return
        if (card != null && (!backupScope.accepts(card) || cards.size != 1)) return
        val selectedReserve = reserveGb * 1_000_000_000L
        val selectedOrder = copyOrder
        val selectedMode = mode
        val selectedScope = backupScope
        val selectedArchive = archiveRelative
        val selectedSound = sound
        val selectedVibration = vibration
        val sessionStarted = SystemClock.elapsedRealtime()
        simulatedDisconnected.set(false)
        physicalDisconnected.set(false)
        activeCardUuid = card?.uuid
        simulationStopRequested = false
        running = true
        cancelling = false
        lastWasTest = card == null
        lastRange = dateRange
        realSession = card?.key
        if (card != null) attempted = card.key
        status = BackupState("scanning", "Sprawdzanie plików…", modeLabel = selectedMode.label, scopeLabel = "${selectedScope.label} • ${dateRange.label}")
        backupJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(Dispatchers.IO) {
                    val source: File
                    val destination: File
                    val available: () -> Boolean
                    if (card == null) {
                        source = File(testRoot(), "TestCard")
                        ensureDirectory(source)
                        destination = File(testRoot(), "Backup")
                        available = { !simulatedDisconnected.get() && source.isDirectory }
                    } else {
                        source = selectedScope.source(File(card.path))
                        val archiveCard = File(archiveRoot(selectedArchive), requireNotNull(card.archiveId))
                        check(archiveCard.canonicalFile == archiveCard.absoluteFile) { "Nieprawidłowy folder archiwum karty." }
                        destination = selectedScope.destination(archiveCard)
                        check(destination.canonicalFile == destination.absoluteFile) { "Nieprawidłowy folder docelowy." }
                        available = { !physicalDisconnected.get() && isCardMounted(context, card) && source.isDirectory }
                    }
                    runBackup(source, destination, cache, selectedMode, available, if (card == null) null else selectedScope, selectedReserve, selectedOrder, dateRange) { next ->
                        withContext(Dispatchers.Main.immediate) { status = next.copy(scopeLabel = "${selectedScope.label} • ${dateRange.label}") }
                    }
                }
                val result = status
                recordResult(card, selectedMode, result.phase, result)
                if (result.copied + result.skipped > 0) signalSuccess(context, selectedSound, selectedVibration)
            } catch (e: CancellationException) {
                if (cancelling && status.phase !in listOf("success", "partial")) {
                    status = status.copy(phase = "cancelled", message = "Ukończone kopie zachowano. Ponów backup, aby skopiować pozostałe pliki.",
                        elapsedMs = SystemClock.elapsedRealtime() - sessionStarted)
                    recordResult(card, selectedMode, "cancelled", status)
                }
                throw e
            } catch (e: Exception) {
                val elapsed = SystemClock.elapsedRealtime() - sessionStarted
                val disconnected = e is SourceDisconnected || (card == null && simulatedDisconnected.get()) ||
                    (card != null && (physicalDisconnected.get() || withContext(Dispatchers.IO) { runCatching { !isCardMounted(context, card) || !selectedScope.source(File(card.path)).isDirectory }.getOrDefault(false) }))
                status = status.copy(phase = if (disconnected) "disconnected" else "error",
                    message = if (disconnected) "Karta odłączona. Ukończone kopie zachowano. Podłącz kartę ponownie, aby dokończyć backup." else e.localizedMessage ?: "Nieznany błąd", elapsedMs = elapsed)
                Log.w("DashBackupUSB", status.message, e)
                recordResult(card, selectedMode, if (disconnected) "disconnected" else "error", status)
            }
            finally { activeCardUuid = null; running = false; cancelling = false; backupJob = null }
        }
    }
    LaunchedEffect(mountRevision) {
        while (true) {
            permission = Environment.isExternalStorageManager()
            if (permission) {
                try {
                    val detected = withContext(Dispatchers.IO) {
                        Triple(detectCards(context), Environment.getExternalStorageDirectory().usableSpace, Environment.getExternalStorageDirectory().totalSpace)
                    }
                    cards = detected.first
                    phoneFree = detected.second
                    phoneTotal = detected.third
                    detectionError = null
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { cards = emptyList(); detectionError = e.localizedMessage }
            } else { cards = emptyList() }
            delay(1000)
        }
    }
    // Trigger once per observed mount; never automatically retry a failed backup while mounted.
    val eligible = cards.singleOrNull()?.takeIf { backupScope.accepts(it) }
    LaunchedEffect(cards.map { it.key }, eligible?.key, permission, running, auto, detectionError, dialogsOpen, testingSignal, backupScope, askDates, pendingDateRequest) {
        if (!permission || detectionError != null) return@LaunchedEffect
        if (attempted != null && cards.none { it.key == attempted }) {
            attempted = null
        }
        if (!running && realSession != null && cards.none { it.key == realSession }) {
            realSession = null
            // Keep the last result visible until the next backup starts.
        }
        if (auto && !running && !dialogsOpen && !testingSignal && eligible != null && attempted != eligible.key && pendingDateRequest == null) {
            if (askDates) chooseDates(eligible) else startBackup(eligible)
        }
    }
    LaunchedEffect(pendingDateRequest, dialogsOpen, cards.map { it.key }, running) {
        val request = pendingDateRequest
        if (request != null && !dialogsOpen && !running) {
            pendingDateRequest = null
            val present = cards.singleOrNull()?.takeIf { it.key == request.first.key && backupScope.accepts(it) }
            if (present != null) startBackup(present, request.second)
        }
    }
    LaunchedEffect(cards.map { it.key }, dateCard, previewRequest) {
        val selected = dateCard
        if (selected != null && cards.none { it.key == selected.key }) dateCard = null
        if (previewRequest?.first?.key?.let { k -> cards.none { it.key == k } } == true) previewRequest = null
    }
    LaunchedEffect(pendingSimulation, dialogsOpen, cards.isEmpty(), running, testingSignal) {
        if (pendingSimulation && !dialogsOpen) {
            pendingSimulation = false
            if (cards.isEmpty() && !running && !testingSignal) startBackup()
        }
    }
    BackHandler(enabled = (showArchive || showHistory || showSettings) && !showFolder && !showUsb && clearHistoryMode == null) {
        if (showSettings) showSettings = false
        else { showArchive = false; showHistory = false }
    }
    LaunchedEffect(updateRepo, running) {
        if (!running && validRepo(updateRepo)) {
            // Best effort, never block USB backup. Manual checks provide errors.
            try { availableUpdate = withContext(Dispatchers.IO) { checkRelease(context, updateRepo) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
    LaunchedEffect(availableUpdate?.tag, notifications) {
        if (notifications) availableUpdate?.let { runCatching { notifyUpdate(context, it, preferences) } }
    }
    val activePhase = status.phase in listOf("scanning", "copying", "verifying")
    val attachedToResult = !lastWasTest && realSession != null && cards.any { it.key == realSession }
    val showResult = status.phase in listOf("success", "partial") && (attachedToResult || (lastWasTest && cards.isEmpty()))
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (showSettings) "Ustawienia" else "DashBackup", fontSize = 25.sp, fontWeight = FontWeight.Bold)
                    if (!showSettings) Text("Automatyczny backup nagrań", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (showSettings) TextButton(onClick = { showSettings = false }) { Text("Gotowe") }
                else IconButton(enabled = !running && !testingSignal, onClick = { showArchive = false; showHistory = false; showSettings = true }) {
                    Icon(painterResource(R.drawable.ic_db_settings), contentDescription = "Ustawienia", modifier = Modifier.size(25.dp))
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    showSettings -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SettingsHeading("Zakres backupu")
                            BackupScope.entries.forEach { option ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = backupScope == option, enabled = !running, onClick = {
                                        if (backupScope != option) {
                                            backupScope = option
                                            preferences.edit().putString("backup_scope_v92", option.name).apply()
                                            // Re-evaluate the currently mounted card after leaving settings.
                                            attempted = null
                                            realSession = null
                                        }
                                    })
                                    Column(Modifier.weight(1f)) {
                                        Text(option.label, fontWeight = FontWeight.Medium)
                                        Text(option.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            Text("Poza trybem VIOFO automatyczny start dotyczy każdej pojedynczej dostępnej pamięci wymiennej. Zmiana zakresu nie usuwa poprzednich kopii.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Wolne miejsce")
                            Text("Rezerwa pamięci: $reserveGb GB. Kopiujemy wyłącznie całe pliki.")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                listOf(1, 5, 10, 15, 20, 50).forEach { gb ->
                                    TextButton(onClick = { reserveGb = gb; preferences.edit().putInt("reserve_gb_v10", gb).apply() }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(0.dp)) { Text("$gb", color = if (reserveGb == gb) Green else Blue) }
                                }
                            }
                            CopyOrder.entries.forEach { option ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = copyOrder == option, onClick = { copyOrder = option; preferences.edit().putString("copy_order_v10", option.name).apply() })
                                    Text(option.label)
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Aktualizacje")
                            Text("Wersja ${installedVersion(context)} • GitHub Releases", fontSize = 12.sp)
                            TextButton(onClick = { showUpdates = true }) { Text("Sprawdź aktualizacje / konfiguracja") }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Powiadomienia o nowych wersjach", modifier = Modifier.weight(1f))
                                Switch(checked = notifications, onCheckedChange = {
                                    notifications = it
                                    preferences.edit().putBoolean("notify_updates_v102", it).apply()
                                    if (it && Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) requestNotifications.launch("android.permission.POST_NOTIFICATIONS")
                                })
                            }
                            Text("Sprawdzanie po uruchomieniu aplikacji i po backupie; bez stałej usługi w tle.", fontSize = 12.sp)
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Weryfikacja")
                            VerifyMode.entries.forEach { option ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = mode == option, enabled = !running, onClick = {
                                        mode = option
                                        preferences.edit().putString("mode_v5", option.name).apply()
                                    })
                                    Column(Modifier.weight(1f)) {
                                        Text(option.label, fontWeight = FontWeight.Medium)
                                        Text(option.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Automatyzacja")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Automatyczny start dla wybranego zakresu", modifier = Modifier.weight(1f))
                                Switch(checked = auto, enabled = !running, onCheckedChange = {
                                    auto = it
                                    preferences.edit().putBoolean("auto_v5", it).apply()
                                })
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Daty nagrań")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Pytaj o zakres dat po podłączeniu karty", modifier = Modifier.weight(1f))
                                Switch(checked = askDates, onCheckedChange = { askDates = it; preferences.edit().putBoolean("ask_dates_v101", it).apply() })
                            }
                            Text("Wyłącz, aby zachować bezobsługowy backup wszystkich nagrań bez podglądu. Zawsze możesz ręcznie wybrać daty, kategorie i podgląd na ekranie głównym.", fontSize = 12.sp)
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Sygnały zakończenia")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Dźwięk po zakończeniu", modifier = Modifier.weight(1f))
                                Switch(checked = sound, enabled = !running, onCheckedChange = {
                                    sound = it; preferences.edit().putBoolean("sound_v6", it).apply()
                                })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Wibracja po zakończeniu", modifier = Modifier.weight(1f))
                                Switch(checked = vibration, enabled = !running, onCheckedChange = {
                                    vibration = it; preferences.edit().putBoolean("vibration_v6", it).apply()
                                })
                            }
                            TextButton(enabled = !testingSignal, onClick = {
                                testingSignal = true
                                scope.launch {
                                    try { signalSuccess(context, sound, vibration) }
                                    finally { testingSignal = false }
                                }
                            }) { Text("Testuj dźwięk i wibrację (bez historii)") }
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            SettingsHeading("Ekran i diagnostyka")
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Udostępnij tryb testowy", modifier = Modifier.weight(1f))
                                Switch(checked = showTest, enabled = !running, onCheckedChange = {
                                    showTest = it; preferences.edit().putBoolean("show_test_v6", it).apply()
                                })
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Nie wygaszaj ekranu także w oczekiwaniu", modifier = Modifier.weight(1f))
                                Switch(checked = keepAwakeIdle, onCheckedChange = {
                                    keepAwakeIdle = it; preferences.edit().putBoolean("keep_awake_idle_v9", it).apply()
                                })
                            }
                            Text("Podczas backupu ekran zawsze pozostaje włączony.", fontSize = 12.sp, color = Color.Gray)
                            TextButton(onClick = { showUsb = true }) { Text("Diagnostyka USB") }
                            TextButton(onClick = {
                                scope.launch {
                                    try {
                                        val snapshot = status
                                        val report = withContext(Dispatchers.IO) {
                                            "DashBackup ${installedVersion(context)}\n" + usbDiagnostics(context) +
                                            "\nWolne miejsce telefonu: ${Environment.getExternalStorageDirectory().usableSpace} B\n" +
                                            "Tryb: ${mode.label}; zakres: ${backupScope.label}; rezerwa: $reserveGb GB\n" +
                                            "Ostatni wynik: ${snapshot.phase}; ${snapshot.copied} kopii; ${snapshot.skipped} pominięto; ${snapshot.message}\n" +
                                            "Historia (bez nazw kart):\n" + history.take(10).joinToString("\n") { "${Date(it.timestamp)}: ${it.result}, ${it.copied} kopii, ${it.skipped} pominięto" }
                                        }
                                        shareDiagnostics(context, report)
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { diagnosticMessage = e.localizedMessage ?: "Nie można udostępnić raportu." }
                                }
                            }) { Text("Eksportuj raport diagnostyczny TXT") }
                            Text("Raport może zawierać ścieżki, identyfikatory karty i ostatni błąd. Sprawdź przed udostępnieniem.", fontSize = 12.sp)
                            diagnosticMessage?.let { Text(it, color = Red) }
                            if (showTest) {
                                TextButton(enabled = !running && !testingSignal && cards.isEmpty(), onClick = {
                                    pendingSimulation = true; showSettings = false
                                }) { Text("Symuluj podłączenie karty") }
                                Text("Documents/DashBackup/TestCard → Backup", fontSize = 11.sp, color = Color.Gray)
                            }
                            HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            SettingsHeading("Archiwum")
                            Text("Folder archiwum: Documents/$archiveRelative", fontSize = 12.sp)
                            TextButton(onClick = { folderDraft = archiveRelative; folderError = null; showFolder = true }) { Text("Zmień folder docelowy") }
                            Text("Tryb ultraszybki nie wykrywa zmian zawartości przy identycznych metadanych. Nowe kopie są zawsze sprawdzane SHA-256.", fontSize = 12.sp, color = Color.Gray)
                    }
                    showArchive -> ArchivePage(context, archiveRelative, showTest)
                    showHistory -> HistoryPage(context, history, !running, { clearHistoryMode = it })
                    else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (availableUpdate != null && !running) TextButton(onClick = { showUpdates = true }) { Text("Dostępna aktualizacja ${availableUpdate?.tag}") }
                        val card = cards.singleOrNull()
                        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = if (eligible != null) Color(0xFF192D26) else Color(0xFF202631))) {
                            Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(painterResource(R.drawable.ic_db_usb), contentDescription = null, tint = if (eligible != null) Green else Blue, modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(when { !permission -> "Dostęp do pamięci wyłączony"; cards.isEmpty() -> "Brak karty"; cards.size > 1 -> "Kilka pamięci USB"; eligible != null && card?.viofoLayout == true -> "Karta VIOFO podłączona"; eligible != null -> "Karta podłączona"; else -> "Pamięć USB podłączona" }, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(card?.let { "${Formatter.formatFileSize(context, it.total)} • wolne ${Formatter.formatFileSize(context, it.free)}" } ?: "USB-C / microSD", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        when {
                            !permission -> {
                                CenterStatus("Wymagane uprawnienia", "Zezwól aplikacji na dostęp do plików.", Blue, R.drawable.ic_db_usb)
                                Button(onClick = { context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))) }, modifier = Modifier.fillMaxWidth()) { Text("Nadaj uprawnienia") }
                            }
                            activePhase -> {
                                val fraction = if (status.total > 0) (status.done.toDouble() / status.total).toFloat().coerceIn(0f, 1f) else 0f
                                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(Modifier.size(94.dp), contentAlignment = Alignment.Center) {
                                        if (status.phase == "scanning" || status.phase == "verifying") CircularProgressIndicator(Modifier.fillMaxSize(), strokeWidth = 6.dp)
                                        else CircularProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxSize(), strokeWidth = 6.dp)
                                        Text(if (status.phase == "scanning") "…" else "${(fraction * 100).toInt()}%", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                    }
                                    Text(when (status.phase) { "scanning" -> "Sprawdzanie plików"; "verifying" -> "Weryfikacja SHA-256"; else -> "Kopiowanie" }, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                                    Text(status.message, fontSize = 13.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF202631))) {
                                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (status.phase != "scanning") Text("${Formatter.formatFileSize(context, status.done)} / ${Formatter.formatFileSize(context, status.total)}", fontWeight = FontWeight.SemiBold)
                                        Row(Modifier.fillMaxWidth()) {
                                            StatCell("Ukończono", status.copied.toString(), Modifier.weight(1f))
                                            StatCell("Pominięto", status.skipped.toString(), Modifier.weight(1f))
                                        }
                                        if (status.phase == "copying") {
                                            Row(Modifier.fillMaxWidth()) {
                                                StatCell("Aktualnie", String.format(Locale.getDefault(), "%.1f MB/s", status.currentSpeed / 1_000_000), Modifier.weight(1f), Blue)
                                                StatCell("Pozostało (szac.)", status.eta?.let { duration(it * 1000) } ?: "—", Modifier.weight(1f))
                                            }
                                            Text(String.format(Locale.getDefault(), "Średnio: %.1f MB/s", status.speed / 1_000_000), fontSize = 12.sp)
                                        }
                                        Text("Czas: ${duration(status.elapsedMs)}", fontSize = 12.sp)
                                    }
                                }
                                OutlinedButton(enabled = running && !cancelling, onClick = { cancelling = true; backupJob?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text(if (cancelling) "Anulowanie…" else "Anuluj backup") }
                                if (running && lastWasTest && showTest) TextButton(enabled = !simulationStopRequested, onClick = { simulationStopRequested = true; simulatedDisconnected.set(true) }) { Text(if (simulationStopRequested) "Odłączanie…" else "Symuluj odłączenie karty", color = Red) }
                            }
                            showResult -> {
                                val title = when { status.phase == "partial" -> "Kopia częściowa"; status.scannedFiles == 0 -> "Brak plików"; status.copied == 0 -> "Wszystko w archiwum"; else -> "Kopia gotowa!" }
                                CenterStatus(title, if (status.phase == "partial") status.message else if (attachedToResult) "Odmontuj kartę w systemie przed wyjęciem." else "Symulacja zakończona.", if (status.phase == "partial") Color(0xFFFBBF24) else Green, if (status.phase == "partial") R.drawable.ic_db_alert else R.drawable.ic_db_check)
                                ResultCard(context, status, lastWasTest)
                            }
                            status.phase in listOf("error", "disconnected", "cancelled") && (cards.isEmpty() || attachedToResult || lastWasTest) -> {
                                CenterStatus(when(status.phase) { "cancelled" -> "Backup anulowany"; "disconnected" -> "Karta odłączona"; else -> "Błąd backupu" }, status.message, if (status.phase == "cancelled") Color(0xFFFBBF24) else Red, R.drawable.ic_db_alert)
                                Text("Zachowano: ${status.copied} plików • ${Formatter.formatFileSize(context, status.committedBytes)}", fontSize = 13.sp)
                            }
                            else -> {
                                CenterStatus(if (cards.isEmpty()) "Oczekiwanie na kartę" else if (eligible != null) "Karta gotowa" else "Wykryto pamięć wymienną", when {
                                    cards.isEmpty() -> "Podłącz czytnik USB z kartą microSD."
                                    cards.size > 1 -> "Do backupu na dwa nośniki wybierz Szybkie rączki."
                                    eligible == null && (card?.readable != true || card.archiveId == null) -> "Brak dostępu do plików lub identyfikatora karty."
                                    eligible == null -> "Brak struktury DCIM/Movie. Zmień zakres backupu w ustawieniach."
                                    auto -> if (askDates) "Wybierz zakres dat, aby rozpocząć backup." else "Automatyczny backup rozpocznie się po wykryciu karty."
                                    else -> "Automatyczny start wyłączony."
                                }, Blue, R.drawable.ic_db_usb)
                                if (status.phase in listOf("success", "partial")) {
                                    Text("Ostatni backup${if (lastWasTest) " • test" else ""}", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    ResultCard(context, status, lastWasTest)
                                }
                            }
                        }
                        if (permission && !running) {
                            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                                cards.singleOrNull { it.viofoLayout }?.let { attempted = it.key }
                                showQuickHands = true
                            }) { Text("Szybkie rączki • 2 karty + telefon") }
                        }
                        if (permission && eligible != null && !running && (!auto || status.phase in listOf("error", "cancelled", "disconnected", "partial"))) {
                            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                                if (realSession == eligible.key && status.phase in listOf("error", "cancelled", "disconnected", "partial")) startBackup(eligible, lastRange)
                                else if (askDates) chooseDates(eligible) else startBackup(eligible)
                            }) { Text(if (realSession == eligible.key && !lastRange.isAll) "Ponów wybrany okres" else "Rozpocznij backup karty") }
                        }
                        if (permission && eligible != null && !running) {
                            OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { chooseDates(eligible) }) { Text("Wybierz daty, typ i podgląd karty") }
                        }
                        if (detectionError != null && !running) Text(detectionError ?: "", color = Red, fontSize = 12.sp)
                        if (permission && !activePhase) {
                            val total = phoneTotal
                            val free = phoneFree
                            if (total != null && free != null && total > 0) {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("Wolna pamięć telefonu", Modifier.weight(1f), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(Formatter.formatFileSize(context, free), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    }
                                    LinearProgressIndicator(progress = { (free.toDouble() / total).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                        Text("${backupScope.label} • ${mode.label} • ${if (auto) "Auto" else "Ręczny"} • v${installedVersion(context)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
                    }
                }
            }
            if (!showSettings) NavigationBar(containerColor = Color(0xFF181E28)) {
                NavigationBarItem(selected = !showArchive && !showHistory, onClick = { showArchive = false; showHistory = false }, icon = { Icon(painterResource(R.drawable.ic_db_home), null, Modifier.size(23.dp)) }, label = { Text("Główna") })
                NavigationBarItem(selected = showArchive, enabled = permission && !running && !testingSignal, onClick = { showHistory = false; showArchive = true }, icon = { Icon(painterResource(R.drawable.ic_db_folder), null, Modifier.size(23.dp)) }, label = { Text("Archiwum") })
                NavigationBarItem(selected = showHistory, enabled = permission && !running && !testingSignal, onClick = { showArchive = false; showHistory = true }, icon = { Icon(painterResource(R.drawable.ic_db_history), null, Modifier.size(23.dp)) }, label = { Text("Historia") })
            }
        }
    }
    if (showQuickHands) QuickHandsDialog(context, cards, preferences, cache, archiveRelative,
        reserveGb * 1_000_000_000L, copyOrder, close = {
            cards.singleOrNull { it.viofoLayout }?.let { attempted = it.key }
            showQuickHands = false
        })
    dateCard?.let { selected ->
        RecordingDateDialog(close = { dateCard = null }, confirm = { range ->
            previewRequest = selected to range
            dateCard = null
        })
    }
    previewRequest?.let { (card, range) ->
        key(card.key, range) {
            BackupPreviewDialog(context, range, card.total, card.free, phoneFree ?: 0L,
                reserveGb * 1_000_000_000L,
                load = {
                    val root = backupScope.source(File(card.path))
                    check(isCardMounted(context, card)) { "Karta nie jest dostępna." }
                    var lastCheck = 0L
                    scanFiles(root, checkSource = {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastCheck >= 250) {
                            if (!isCardMounted(context, card)) throw SourceDisconnected()
                            lastCheck = now
                        }
                    },
                        include = { backupScope.includes(it) }).map { file ->
                        PreviewEntry(file, file.relativeTo(root).invariantSeparatorsPath, file.length(), file.lastModified(), isVideo(file), ledgerHash(cache, file) != null)
                    }.sortedByDescending { it.time }
                }, close = { previewRequest = null }, confirm = { selected ->
                    pendingDateRequest = card to selected
                    previewRequest = null
                })
        }
    }
    if (showUpdates) UpdateDialog(context, updateRepo, availableUpdate,
        onRepo = { updateRepo = it; preferences.edit().putString("update_repo_v10", it).apply(); availableUpdate = null },
        onRelease = { availableUpdate = it }, onBusy = { updateBusy = it }, close = { showUpdates = false })
    if (showUsb) UsbDialog(context) { showUsb = false }
            if (clearHistoryMode != null) {
                AlertDialog(onDismissRequest = { clearHistoryMode = null },
                    title = { Text(if (clearHistoryMode == "test") "Usunąć wpisy testowe?" else "Wyczyścić całą historię?") },
                    text = { Text("Usunięte zostaną wyłącznie wpisy historii. Nagrania i rejestr zweryfikowanych kopii pozostaną bez zmian.") },
                    confirmButton = { TextButton(enabled = !running, onClick = {
                        history = if (clearHistoryMode == "test") history.filterNot { it.source == "Symulacja" } else emptyList()
                        saveHistory(preferences, history)
                        clearHistoryMode = null
                    }) { Text("Usuń", color = Red) } },
                    dismissButton = { TextButton(onClick = { clearHistoryMode = null }) { Text("Anuluj") } })
            }
            if (showFolder) {
                AlertDialog(onDismissRequest = { showFolder = false },
                    title = { Text("Folder archiwum") },
                    text = {
                        Column {
                            Text("Podfolder pamięci wewnętrznej Documents. Pliki testowe nadal trafiają do dotychczasowego folderu.")
                            OutlinedTextField(value = folderDraft, onValueChange = { folderDraft = it; folderError = null },
                                label = { Text("Ścieżka w Documents") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            TextButton(onClick = { folderDraft = DEFAULT_ARCHIVE; folderError = null }) { Text("Przywróć domyślny") }
                            Text("Zmiana nie przenosi starych kopii. W nowym folderze może być konieczny ponowny backup.", fontSize = 12.sp)
                            folderError?.let { Text(it, color = Red) }
                        }
                    }, confirmButton = { TextButton(onClick = {
                        try {
                            archiveRoot(folderDraft)
                            archiveRelative = folderDraft.trim()
                            preferences.edit().putString("archive_path_v7", archiveRelative).apply()
                            showFolder = false
                        } catch (e: Exception) { folderError = e.localizedMessage ?: "Nieprawidłowy folder" }
                    }) { Text("Zapisz") } },
                    dismissButton = { TextButton(onClick = { showFolder = false }) { Text("Anuluj") } })
            }


}

@Composable
private fun CenterStatus(title: String, subtitle: String, tint: Color, icon: Int) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Surface(shape = androidx.compose.foundation.shape.CircleShape, color = tint.copy(alpha = 0.13f), modifier = Modifier.size(54.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(painterResource(icon), null, Modifier.size(32.dp), tint = tint) }
        }
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(subtitle, fontSize = 13.sp, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurface) {
    Column(modifier.padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = tint)
    }
}

@Composable
private fun ResultCard(context: Context, status: BackupState, test: Boolean) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF202631))) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("${status.modeLabel} • ${if (test) "Symulacja" else status.scopeLabel}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth()) {
                StatCell("Skopiowano", status.copied.toString(), Modifier.weight(1f), Green)
                StatCell("Pominięto", status.skipped.toString(), Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth()) {
                StatCell("Dane", Formatter.formatFileSize(context, status.committedBytes), Modifier.weight(1f))
                StatCell("Czas", duration(status.elapsedMs), Modifier.weight(1f))
            }
            HorizontalDivider(color = Color(0xFF394353))
            Text("Sprawdzono: ${status.scannedFiles} • Z rejestru: ${status.cachedSkipped} • Pełne porównania: ${status.skipped - status.cachedSkipped}", fontSize = 11.sp)
            if (status.committedBytes > 0) Text(String.format(Locale.getDefault(), "Średnia całej operacji: %.1f MB/s", status.speed / 1_000_000), fontSize = 12.sp)
            if (status.remainingFiles > 0) Text("Pozostało: ${status.remainingFiles} plików • ${Formatter.formatFileSize(context, status.remainingBytes)}", color = Color(0xFFFBBF24), fontSize = 13.sp)
            if (status.copied > 0) Text("Nowe kopie zweryfikowane SHA-256", color = Green, fontSize = 12.sp)
            else if (status.remainingFiles == 0) Text(if (status.scannedFiles == 0) "Nie znaleziono plików" else "Brak nowych danych", color = Green, fontSize = 12.sp)
        }
    }
}

@Composable
private fun HistoryPage(context: Context, history: List<HistoryItem>, enabled: Boolean, clear: (String) -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Historia backupów", fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Text("Automatyczny start po powrocie na ekran główny.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (history.isEmpty()) Text("Brak zapisanych operacji.")
        else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = enabled && history.any { it.source == "Symulacja" }, onClick = { clear("test") }) { Text("Usuń testowe") }
                TextButton(enabled = enabled, onClick = { clear("all") }) { Text("Wyczyść historię", color = Red) }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(history) { entry ->
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF202631))) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(entry.timestamp)), fontWeight = FontWeight.SemiBold)
                            Text("${entry.source} • ${entry.mode}", fontSize = 12.sp)
                            Text(when (entry.result) { "success" -> "Zakończono"; "partial" -> "Kopia częściowa – limit pamięci"; "cancelled" -> "Anulowano"; "disconnected" -> "Karta odłączona – kopia niepełna"; else -> "Błąd – kopia niepełna" }, color = when (entry.result) { "success" -> Green; "cancelled", "partial" -> Color(0xFFFBBF24); else -> Red })
                            Text("Skopiowano: ${entry.copied} • Pominięto: ${entry.skipped}", fontSize = 13.sp)
                            Text("${Formatter.formatFileSize(context, entry.bytes)} • ${duration(entry.elapsedMs)}", fontSize = 12.sp)
                            if (entry.result != "success") Text(entry.message, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsHeading(title: String) {
    Text(title, color = Blue, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
}

private val archiveTimestamp = Regex("^(\\d{4}_\\d{4}_\\d{6})(?:_|\\.)")
private val archiveDateParser = DateTimeFormatter.ofPattern("uuuu_MMdd_HHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
private fun ArchiveEntry.recordedAt(): LocalDateTime? = archiveTimestamp.find(file.name)?.groupValues?.get(1)?.let {
    runCatching { LocalDateTime.parse(it, archiveDateParser) }.getOrNull()
}
private fun ArchiveEntry.displayTime(): LocalDateTime = recordedAt() ?: LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(modified), ZoneId.systemDefault())
private fun ArchiveEntry.category(): String = listOfNotNull(
    when (camera) { "F" -> "Przód"; "R" -> "Tył"; "I" -> "Wnętrze"; else -> null },
    if (parking) "Parking" else null, if (protected) "RO" else null,
    if (photo) "Zdjęcie" else null
).joinToString(" • ").ifBlank { if (isVideo(file)) "Nagranie" else "Plik" }

private val thumbnails = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
}
private val thumbnailSlots = Semaphore(2)

@Composable
private fun ArchiveThumbnail(entry: ArchiveEntry, open: () -> Unit) {
    val key = "${entry.file.absolutePath}|${entry.size}|${entry.modified}"
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = key) {
        value = thumbnails.get(key)
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                thumbnailSlots.withPermit {
                    thumbnails.get(key) ?: try {
                        val size = Size(320, 180)
                        val result = when {
                            isVideo(entry.file) -> ThumbnailUtils.createVideoThumbnail(entry.file, size, null)
                            entry.photo -> ThumbnailUtils.createImageThumbnail(entry.file, size, null)
                            else -> null
                        }
                        result?.also { thumbnails.put(key, it) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
            }
        }
    }
    Box(Modifier.width(100.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).clickable(onClick = open), contentAlignment = Alignment.Center) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF263449)) {
            Box(contentAlignment = Alignment.Center) {
                val image = bitmap
                if (image != null) Image(image.asImageBitmap(), contentDescription = "Miniatura ${entry.file.name}", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(painterResource(R.drawable.ic_db_folder), contentDescription = "Brak miniatury", tint = Blue, modifier = Modifier.size(26.dp))
            }
        }
    }
}

private fun shareArchiveFile(context: Context, file: File) {
    check(file.isFile) { "Plik nie jest już dostępny." }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = context.contentResolver.getType(uri) ?: "application/octet-stream"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Udostępnij nagranie"))
}

private fun deleteArchiveEntry(root: File, entry: ArchiveEntry) {
    val base = root.canonicalFile
    val file = entry.file
    check(file.canonicalFile == file.absoluteFile && file.canonicalFile.toPath().startsWith(base.toPath()) && file != base && !Files.isSymbolicLink(file.toPath())) { "Nieprawidłowa ścieżka archiwum." }
    check(file.isFile && file.length() == entry.size && file.lastModified() == entry.modified) { "Plik zmienił się. Odśwież archiwum." }
    check(file.delete()) { "Nie udało się usunąć pliku." }
    thumbnails.remove("${file.absolutePath}|${entry.size}|${entry.modified}")
}

@Composable
private fun ArchivePage(context: Context, archiveRelative: String, showTest: Boolean) {
    var test by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(ArchiveFilter.ALL) }
    var search by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<ArchiveEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var openError by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<ArchiveEntry?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val dateFormatter = remember { DateTimeFormatter.ofPattern("d MMMM uuuu", Locale("pl", "PL")) }
    val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm:ss") }
    LaunchedEffect(test, archiveRelative, refresh) {
        loading = true
        entries = emptyList()
        error = null
        try {
            entries = withContext(Dispatchers.IO) { listArchive(if (test) File(testRoot(), "Backup") else archiveRoot(archiveRelative), test)
                .sortedWith(compareByDescending<ArchiveEntry> { it.displayTime() }.thenByDescending { it.relative }) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: "Nie można odczytać archiwum" }
        finally { loading = false }
    }
    val visible = remember(entries, filter, search) { entries.filter { entry ->
        val q = search.trim()
        entry.matches(filter) && (q.isBlank() || entry.relative.contains(q, true) || entry.category().contains(q, true) || entry.displayTime().format(dateFormatter).contains(q, true) || entry.displayTime().format(timeFormatter).contains(q, true) || entry.displayTime().toLocalDate().toString().contains(q, true))
    } }
    val total = remember(entries) { entries.sumOf { it.size } }
    val recordings = remember(entries) { entries.count { isVideo(it.file) } }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Archiwum nagrań", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(enabled = !loading && !deleting, onClick = { openError = null; refresh++ }) { Text("Odśwież") }
        }
        Text("$recordings nagrań • ${entries.size} plików • ${Formatter.formatFileSize(context, total)}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (showTest) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Archiwum testowe", modifier = Modifier.weight(1f))
            Switch(checked = test, enabled = !deleting, onCheckedChange = { test = it; filter = ArchiveFilter.ALL; openError = null })
        }
        OutlinedTextField(value = search, onValueChange = { search = it }, placeholder = { Text("Szukaj daty, godziny lub pliku") }, singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ArchiveFilter.entries.forEach { option -> FilterChip(selected = filter == option, onClick = { filter = option }, label = { Text(option.label) }) }
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = Red) }
        openError?.let { Text(it, color = Red) }
        if (!loading && error == null && visible.isEmpty()) Text("Brak plików w tym widoku.")
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items(visible.size, key = { index -> visible[index].relative }) { index ->
                val entry = visible[index]
                val date = entry.displayTime().toLocalDate()
                if (index == 0 || visible[index - 1].displayTime().toLocalDate() != date) {
                    Text(date.format(dateFormatter), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                }
                val open = {
                    openError = null
                    try { openArchiveFile(context, entry.file) } catch (e: Exception) { openError = e.localizedMessage ?: "Nie można otworzyć pliku" }
                }
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ArchiveThumbnail(entry, open)
                    Column(Modifier.weight(1f).clickable(onClick = open), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(if (entry.recordedAt() != null) entry.displayTime().format(timeFormatter) else entry.file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                        Text(entry.category(), fontSize = 12.sp, color = if (entry.protected) Red else Blue)
                        if (entry.recordedAt() == null) Text("Data modyfikacji: ${entry.displayTime().format(timeFormatter)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(Formatter.formatFileSize(context, entry.size), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box {
                        IconButton(enabled = !deleting, onClick = { menu = true }) { Text("⋮", fontSize = 25.sp) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Otwórz") }, onClick = { menu = false; open() })
                            DropdownMenuItem(text = { Text("Udostępnij") }, onClick = { menu = false; try { shareArchiveFile(context, entry.file) } catch (e: Exception) { openError = e.localizedMessage ?: "Nie można udostępnić pliku" } })
                            DropdownMenuItem(text = { Text("Usuń z telefonu", color = Red) }, onClick = { menu = false; pendingDelete = entry })
                        }
                    }
                }
                HorizontalDivider(color = Color(0xFF293241))
            }
        }
        Text(if (test) "Archiwum testowe" else "Documents/$archiveRelative", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    pendingDelete?.let { entry ->
        AlertDialog(onDismissRequest = { if (!deleting) pendingDelete = null }, title = { Text("Usunąć kopię z telefonu?") },
            text = { Text("${entry.file.name}\n\nUsunięcie jest trwałe i dotyczy tylko archiwum telefonu. Jeżeli plik nadal jest na karcie, kolejny backup może skopiować go ponownie.") },
            confirmButton = { TextButton(enabled = !deleting, onClick = {
                deleting = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { deleteArchiveEntry(if (test) File(testRoot(), "Backup") else archiveRoot(archiveRelative), entry) }
                        entries = entries.filterNot { it.relative == entry.relative }
                        pendingDelete = null
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { openError = e.localizedMessage ?: "Nie można usunąć pliku"; pendingDelete = null }
                    finally { deleting = false }
                }
            }) { Text("Usuń", color = Red) } }, dismissButton = { TextButton(enabled = !deleting, onClick = { pendingDelete = null }) { Text("Anuluj") } })
    }
}
