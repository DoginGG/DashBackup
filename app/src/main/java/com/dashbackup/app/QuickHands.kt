package com.dashbackup.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

private const val SD_RESERVE = 64L * 1024 * 1024

private data class QuickProgress(
    val phase: String = "idle", val message: String = "", val total: Int = 0,
    val sdFiles: Int = 0, val phoneFiles: Int = 0, val skipped: Int = 0, val remaining: Int = 0,
    val sdBytes: Long = 0, val phoneBytes: Long = 0, val sdBudget: Long = 0, val phoneBudget: Long = 0,
    val active: CopyTarget? = null, val currentBytes: Long = 0, val currentSize: Long = 0
)

private fun writableCard(context: Context, card: CardInfo): Boolean =
    context.getSystemService(StorageManager::class.java).storageVolumes.any {
        !it.isPrimary && it.isRemovable && it.uuid == card.uuid &&
            it.directory?.absolutePath == card.path && it.state == Environment.MEDIA_MOUNTED
    }

private fun checkedChild(root: File, relative: String): File {
    require(root.canonicalFile == root.absoluteFile) { "Nieprawidłowa ścieżka nośnika." }
    val parts = relative.split('/')
    require(parts.all { it.isNotBlank() && it != "." && it != ".." && '\\' !in it }) { "Nieprawidłowa ścieżka pliku." }
    val child = File(root, relative)
    require(child.canonicalFile == child.absoluteFile && child.toPath().startsWith(root.toPath()) && child != root) {
        "Niebezpieczna ścieżka pliku."
    }
    return child
}

private fun makeDir(dir: File) {
    check(dir.canonicalFile == dir.absoluteFile && !Files.isSymbolicLink(dir.toPath())) { "Nieprawidłowy katalog." }
    check(dir.isDirectory || dir.mkdirs()) { "Nie można utworzyć katalogu docelowego." }
}

private fun matchingCopies(original: File): List<File> {
    val parent = requireNotNull(original.parentFile)
    if (!parent.exists()) return emptyList()
    check(parent.isDirectory && parent.canonicalFile == parent.absoluteFile)
    val suffix = if (original.extension.isEmpty()) "" else "." + original.extension
    val stem = if (suffix.isEmpty()) original.name else original.nameWithoutExtension
    val pattern = Regex(Regex.escape(stem) + " \\([0-9]+\\)" + Regex.escape(suffix), RegexOption.IGNORE_CASE)
    return (parent.listFiles() ?: error("Nie można odczytać katalogu docelowego.")).filter {
        !Files.isSymbolicLink(it.toPath()) && it.isFile &&
            (it.name.equals(original.name, true) || pattern.matches(it.name))
    }
}

private fun unusedDestination(original: File): File {
    val parent = requireNotNull(original.parentFile)
    makeDir(parent)
    var index = 0
    while (true) {
        val suffix = if (index == 0) "" else " ($index)"
        val name = if (original.extension.isEmpty()) original.name + suffix else original.nameWithoutExtension + suffix + "." + original.extension
        val candidate = checkedChild(parent, name)
        if (!candidate.exists() && !Files.isSymbolicLink(candidate.toPath())) return candidate
        index++
    }
}

private suspend fun quickBackup(context: Context, sourceCard: CardInfo, targetCard: CardInfo,
    archive: String, cache: SharedPreferences, reserve: Long, order: CopyOrder,
    range: RecordingRange, disconnected: AtomicBoolean, report: suspend (QuickProgress) -> Unit) {
    require(sourceCard.viofoLayout && sourceCard.archiveId != null && targetCard.archiveId != null &&
        sourceCard.uuid != targetCard.uuid && !targetCard.viofoLayout) { "Wybierz osobną kartę docelową bez struktury VIOFO." }
    val sourceVolume = File(sourceCard.path).canonicalFile
    val targetVolume = File(targetCard.path).canonicalFile
    require(sourceVolume != targetVolume && !sourceVolume.toPath().startsWith(targetVolume.toPath()) &&
        !targetVolume.toPath().startsWith(sourceVolume.toPath()))
    val source = checkedChild(sourceVolume, "DCIM")
    val sd = checkedChild(targetVolume, "DashBackup/VIOFO/${sourceCard.archiveId}/DCIM")
    val phone = checkedChild(archiveRoot(archive), "${sourceCard.archiveId}/DCIM")
    require(listOf(sd, phone).none { it.toPath().startsWith(sourceVolume.toPath()) } &&
        !phone.toPath().startsWith(targetVolume.toPath()))
    var lastCheck = -1000L
    fun mounted(force: Boolean = false) {
        check(!disconnected.get()) { "Nośnik został odłączony. Wznów po ponownym podłączeniu." }
        val now = android.os.SystemClock.elapsedRealtime()
        if (force || now - lastCheck >= 250L) {
            check(isCardMounted(context, sourceCard) && writableCard(context, targetCard) && source.isDirectory) {
                "Karta źródłowa lub docelowa niedostępna."
            }
            lastCheck = now
        }
    }
    mounted(true)
    // Only directories under the explicit destination roots are created.
    makeDir(sd)
    makeDir(phone)
    for (root in listOf(sd, phone)) {
        mounted(true)
        val staging = checkedChild(root, ".dashbackup-staging")
        if (staging.exists()) {
            check(staging.isDirectory && !Files.isSymbolicLink(staging.toPath()))
            staging.listFiles()?.filter {
                it.name.matches(Regex("^\\.quickhands--?[0-9]+\\.part$")) &&
                    it.isFile && !Files.isSymbolicLink(it.toPath())
            }?.forEach { mounted(); it.delete() }
        }
    }
    var p = QuickProgress("scanning", "Skanowanie nagrań…", sdBudget = (sd.usableSpace - SD_RESERVE).coerceAtLeast(0),
        phoneBudget = (phone.usableSpace - reserve).coerceAtLeast(0))
    report(p)
    val files = scanFiles(source, checkSource = { mounted() }, include = {
        val relative = it.relativeTo(source).invariantSeparatorsPath
        isVideo(it) && range.includes(it.name, it.lastModified()) && range.accepts(relative, true)
    }).sortedWith(compareBy<File> {
        if (order == CopyOrder.OLDEST) recordingTime(it.name, it.lastModified()) else -recordingTime(it.name, it.lastModified())
    }.thenBy { it.relativeTo(source).invariantSeparatorsPath })
    p = p.copy(total = files.size, remaining = files.size)
    report(p)
    for (file in files) {
        currentCoroutineContext().ensureActive()
        mounted(true)
        val relative = file.relativeTo(source).invariantSeparatorsPath
        val size = file.length()
        val modified = file.lastModified()
        fun stable() {
            check(file.isFile && file.length() == size && file.lastModified() == modified) { "Nagranie zmieniło się podczas odczytu." }
        }
        val sdOriginal = checkedChild(sd, relative)
        val phoneOriginal = checkedChild(phone, relative)
        val candidates = (matchingCopies(sdOriginal) + matchingCopies(phoneOriginal)).filter { it.length() == size }
        var sourceHash: ByteArray? = null
        var existing: File? = null
        if (candidates.isNotEmpty()) {
            p = p.copy(phase = "verifying", message = "Sprawdzanie istniejących kopii: ${file.name}", active = null, currentBytes = 0, currentSize = 0)
            report(p)
            val hash = sha256(file) { mounted() }
            sourceHash = hash
            stable()
            for (candidate in candidates) {
                mounted(true)
                val oldModified = candidate.lastModified()
                if (hash.contentEquals(sha256(candidate) { mounted() }) && candidate.length() == size && candidate.lastModified() == oldModified) {
                    existing = candidate
                    break
                }
            }
        }
        if (existing != null) {
            mounted(true); stable()
            rememberLedger(cache, file, size, modified, requireNotNull(sourceHash), existing)
            p = p.copy(skipped = p.skipped + 1, remaining = p.remaining - 1)
            report(p)
            continue
        }
        // Try SD first for every individual file. A smaller later file can still fit.
        val target = chooseTarget(size, sd.usableSpace, phone.usableSpace, SD_RESERVE, reserve)
        if (target == null) {
            p = p.copy(message = "Brak miejsca na ${file.name}; sprawdzam kolejne pliki.", active = null, currentBytes = 0, currentSize = 0)
            report(p)
            continue
        }
        val root = if (target == CopyTarget.SD) sd else phone
        val minimum = if (target == CopyTarget.SD) SD_RESERVE else reserve
        val destination = unusedDestination(if (target == CopyTarget.SD) sdOriginal else phoneOriginal)
        val staging = checkedChild(root, ".dashbackup-staging")
        makeDir(staging)
        val temporary = File.createTempFile(".quickhands-", ".part", staging)
        var copied = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            p = p.copy(phase = "copying", message = file.name, active = target, currentBytes = 0, currentSize = size)
            report(p)
            val buffer = ByteArray(1024 * 1024)
            var lastReport = 0L
            file.inputStream().use { input ->
                FileOutputStream(temporary).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        mounted()
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (!fitsInStorage(n.toLong(), root.usableSpace, minimum)) throw StorageLimit()
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        copied += n
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastReport >= 200) {
                            p = p.copy(currentBytes = copied); report(p); lastReport = now
                        }
                    }
                    output.fd.sync()
                }
            }
            stable()
            check(copied == size && temporary.length() == size)
            val hash = digest.digest()
            check(sourceHash == null || hash.contentEquals(sourceHash)) { "Źródło zmieniło zawartość." }
            p = p.copy(phase = "verifying", message = "SHA-256: ${file.name}", currentBytes = copied)
            report(p)
            check(hash.contentEquals(sha256(temporary) { mounted() })) { "Błąd SHA-256." }
            currentCoroutineContext().ensureActive()
            mounted(true); stable()
            check(destination.canonicalFile == destination.absoluteFile && !destination.exists())
            Files.move(temporary.toPath(), destination.toPath())
            p = if (target == CopyTarget.SD) p.copy(sdFiles = p.sdFiles + 1, sdBytes = p.sdBytes + size, remaining = p.remaining - 1)
                else p.copy(phoneFiles = p.phoneFiles + 1, phoneBytes = p.phoneBytes + size, remaining = p.remaining - 1)
            withContext(NonCancellable) {
                rememberLedger(cache, file, size, modified, hash, destination)
                report(p.copy(active = null, currentBytes = 0, currentSize = 0))
            }
        } catch (_: StorageLimit) {
            mounted(true)
            p = p.copy(message = "Zmieniła się dostępna pamięć. Ponów po zwolnieniu miejsca.", active = null, currentBytes = 0, currentSize = 0)
            report(p)
        } finally {
            // Do not touch a disconnected or newly mounted volume.
            if (!disconnected.get() && (target != CopyTarget.SD || writableCard(context, targetCard))) temporary.delete()
        }
    }
    mounted(true)
    report(p.copy(phase = if (p.remaining == 0) "success" else "partial",
        message = if (p.remaining == 0) "Wszystkie wybrane nagrania zabezpieczone." else "Kopia częściowa: ${p.remaining} nagrań pozostało.",
        active = null, currentBytes = 0, currentSize = 0))
}

@Composable
internal fun QuickHandsDialog(context: Context, cards: List<CardInfo>, prefs: SharedPreferences,
    cache: SharedPreferences, archive: String, reserve: Long, order: CopyOrder, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val source = cards.singleOrNull { it.viofoLayout && it.readable && it.archiveId != null }
    val targets = cards.filter { it.archiveId != null && it.readable && !it.viofoLayout && it.uuid != source?.uuid }
    var targetId by remember { mutableStateOf(prefs.getString("quick_target_uuid", null)) }
    val target = targets.singleOrNull { it.uuid == targetId }
    var range by remember { mutableStateOf(RecordingRange.ALL) }
    var dates by remember { mutableStateOf(false) }
    var p by remember { mutableStateOf(QuickProgress()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var confirmed by remember { mutableStateOf(false) }
    val busy = job != null
    val disconnected = remember { AtomicBoolean(false) }
    val activeIds = remember { mutableStateOf(setOf<String>()) }
    DisposableEffect(context) {
        val manager = context.getSystemService(StorageManager::class.java)
        val callback = object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) {
                if (volume.uuid?.let { it in activeIds.value } == true && volume.state !in listOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY)) disconnected.set(true)
            }
        }
        val registered = runCatching { manager.registerStorageVolumeCallback(context.mainExecutor, callback) }.isSuccess
        onDispose { if (registered) runCatching { manager.unregisterStorageVolumeCallback(callback) }; Unit }
    }
    DisposableEffect(busy) {
        val window = (context as? ComponentActivity)?.window
        if (busy) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (busy) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    LaunchedEffect(cards.map { it.key }, targetId) { confirmed = false }
    fun size(n: Long) = Formatter.formatFileSize(context, n.coerceAtLeast(0))
    val ready = cards.size == 2 && source != null && target != null && writableCard(context, target) && range.filters.valid
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Szybkie rączki") },
        text = { Column(Modifier.heightIn(max = 510.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Wykryte nośniki: ${cards.size}/2")
            cards.forEach { card ->
                Text("${card.name} • ${card.uuid ?: "brak UUID"} • ${size(card.free)} wolne")
                Text("${if (card.viofoLayout) "VIOFO" else "Inna karta"} • odczyt: ${card.readable} • zapis: ${writableCard(context, card)}", style = MaterialTheme.typography.bodySmall)
            }
            if (!busy) {
                Text("Źródło: ${source?.name ?: "Nie rozpoznano dokładnie jednej karty VIOFO"}")
                Text("Wybierz kartę docelową (nie VIOFO)")
                targets.forEach { card ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = targetId == card.uuid, onClick = {
                            targetId = card.uuid
                            prefs.edit().putString("quick_target_uuid", card.uuid).apply()
                            confirmed = false
                        })
                        Text("${card.name} • ${card.uuid}")
                    }
                }
                Text("Najpierw karta SD (rezerwa 64 MiB), potem telefon (rezerwa ${size(reserve)}). Bez formatowania i kasowania.")
                TextButton(onClick = { dates = true }) { Text("Daty: ${range.from ?: "wszystkie"} – ${range.to ?: "wszystkie"}") }
                RecordingFilterControls(range.filters) { range = range.copy(filters = it) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = confirmed, enabled = ready, onCheckedChange = { confirmed = it })
                    Text("Potwierdzam zapis na wybranej drugiej karcie")
                }
                if (!ready) Text("Podłącz dokładnie dwie karty. Android musi udostępnić osobne UUID i zapis na docelowej.", color = MaterialTheme.colorScheme.error)
            }
            if (p.phase != "idle") {
                HorizontalDivider()
                Text(p.message)
                Text("Karta SD: ${p.sdFiles} nowych plików • ${size(p.sdBytes)} / ${size(p.sdBudget)} limitu")
                LinearProgressIndicator(progress = { ((p.sdBytes + if (p.active == CopyTarget.SD) p.currentBytes else 0L).toDouble() / p.sdBudget.coerceAtLeast(1)).toFloat().coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth())
                Text("Telefon: ${p.phoneFiles} nowych plików • ${size(p.phoneBytes)} / ${size(p.phoneBudget)} limitu")
                LinearProgressIndicator(progress = { ((p.phoneBytes + if (p.active == CopyTarget.PHONE) p.currentBytes else 0L).toDouble() / p.phoneBudget.coerceAtLeast(1)).toFloat().coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth())
                Text("Już zweryfikowane: ${p.skipped} • Pozostało: ${p.remaining}/${p.total}")
                if (p.total > 0) LinearProgressIndicator(progress = { ((p.total - p.remaining).toFloat() / p.total).coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth())
                if (p.currentSize > 0) Text("Aktualny plik: ${size(p.currentBytes)} / ${size(p.currentSize)}")
            }
        } }, confirmButton = {
            if (busy) TextButton(onClick = { job?.cancel() }) { Text("Anuluj") }
            else TextButton(enabled = ready && confirmed, onClick = {
                val src = source ?: return@TextButton
                val dst = target ?: return@TextButton
                disconnected.set(false)
                activeIds.value = setOfNotNull(src.uuid, dst.uuid)
                job = scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            quickBackup(context, src, dst, archive, cache, reserve, order, range, disconnected) {
                                next -> withContext(Dispatchers.Main.immediate) { p = next }
                            }
                        }
                    } catch (e: CancellationException) {
                        p = p.copy(phase = "cancelled", message = "Anulowano. Ukończone kopie pozostają; ponów, aby wznowić.", active = null)
                        throw e
                    } catch (e: Exception) {
                        p = p.copy(phase = "error", message = e.localizedMessage ?: "Błąd backupu.", active = null)
                    } finally { activeIds.value = emptySet(); job = null; confirmed = false }
                }
            }) { Text(if (p.phase == "idle") "Uruchom" else "Wznów / ponów") }
        }, dismissButton = { TextButton(enabled = !busy, onClick = close) { Text("Zamknij") } })
    if (dates) RecordingDateDialog(close = { dates = false }, confirm = { selected ->
        range = selected.copy(filters = range.filters); dates = false
    })
}
