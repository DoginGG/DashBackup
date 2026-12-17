package com.dashbackup.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

private fun ledgerKey(source: File): String =
    "ledger_v1:" + MessageDigest.getInstance("SHA-256")
        .digest(source.absolutePath.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }

internal fun ledgerHash(cache: SharedPreferences, source: File): String? {
    val record = cache.getString(ledgerKey(source), null) ?: return null
    val parts = record.split(':')
    if (parts.size != 3 || parts[0].toLongOrNull() != source.length() ||
        parts[1].toLongOrNull() != source.lastModified()) return null
    return parts[2].takeIf { it.matches(Regex("[a-f0-9]{64}")) }
}
internal fun rememberLedger(cache: SharedPreferences, source: File, size: Long, modified: Long, hash: ByteArray, destination: File? = null) {
    val hex = hash.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    if (source.isFile && source.length() == size && source.lastModified() == modified) {
        val edit = cache.edit().putString(ledgerKey(source), "$size:$modified:$hex")
        if (destination != null) edit.putString(ledgerKey(source) + ":location", destination.absolutePath)
        check(edit.commit()) { "Nie zapisano rejestru kopii." }
    }
}
internal data class PreviewEntry(val file: File, val relative: String, val size: Long, val modified: Long,
                                 val video: Boolean, val recorded: Boolean) {
    val category get() = classifyRecording(relative)
    val time get() = recordingTime(file.name, modified)
    fun matches(range: RecordingRange): Boolean =
        range.includes(file.name, modified) && range.accepts(relative, video)
}
internal fun previewDate(time: Long): String = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()

@Composable
internal fun BackupPreviewDialog(context: Context, initial: RecordingRange, total: Long, free: Long,
    phoneFree: Long, reserve: Long, load: suspend () -> List<PreviewEntry>, close: () -> Unit,
    confirm: (RecordingRange) -> Unit) {
    var rows by remember { mutableStateOf<List<PreviewEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var filters by remember { mutableStateOf(initial.filters) }
    var skipRemoved by remember { mutableStateOf(initial.skipRemoved) }
    var page by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<PreviewEntry?>(null) }
    LaunchedEffect(Unit) {
        try { rows = withContext(Dispatchers.IO) { load() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.localizedMessage ?: "Nie można odczytać karty." }
    }
    val selection = initial.copy(kind = RecordingKind.ALL, skipRemoved = skipRemoved, filters = filters)
    val selected = remember(rows, selection) { rows.orEmpty().filter { it.matches(selection) } }
    val videos = remember(rows) { rows.orEmpty().filter { it.video } }
    val selectedVideos = remember(selected) { selected.filter { it.video } }
    val bytes = remember(selected) { selected.sumOf { it.size } }
    val known = remember(selected) { selected.count { it.recorded } }
    val budget = (phoneFree - reserve).coerceAtLeast(0)
    val shown = selectedVideos.drop(page * 50).take(50)
    fun size(n: Long) = Formatter.formatFileSize(context, n.coerceAtLeast(0))
    fun dates(list: List<PreviewEntry>): String = if (list.isEmpty()) "—" else
        "${previewDate(list.minOf { it.time })} – ${previewDate(list.maxOf { it.time })}"
    AlertDialog(onDismissRequest = close, title = { Text("Podgląd backupu i karty") },
        text = { Column(Modifier.heightIn(max = 490.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Karta: ${size(total - free)} zajęte / ${size(total)}")
            if (total > 0) LinearProgressIndicator(progress = { ((total-free).toDouble()/total).toFloat().coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth())
            Text("Wolne na karcie: ${size(free)}")
            if (rows == null && error == null) { CircularProgressIndicator(); Text("Skanowanie bez zapisu…") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (rows != null) {
                Text("Nagrania w zakresie skanowania: ${videos.size} • ${dates(videos)}")
                Text("Kategorie (mogą się pokrywać):")
                RecordingKind.entries.filter { it != RecordingKind.ALL }.forEach { k ->
                    Text("${k.label}: ${videos.count { it.category.matches(k) }}", style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                RecordingFilterControls(filters) { filters = it; page = 0 }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Pomijaj wcześniej zweryfikowane, nawet jeśli usunięto z telefonu", modifier = Modifier.weight(1f))
                    Switch(checked = skipRemoved, onCheckedChange = { skipRemoved = it })
                }
                Text("Włącz tylko, jeśli zachowujesz kopie gdzie indziej. Wyłącz, aby pobrać brakujące pliki ponownie. Rejestr sprawdza SHA-256 źródła.", style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                Text("Wybrano ${selected.size} plików (${selectedVideos.size} nagrań) • ${dates(selected)}")
                Text("Rozmiar przed odjęciem duplikatów: ${size(bytes)}")
                Text("Dostępny limit po rezerwie: ${size(budget)}")
                Text("W rejestrze (do weryfikacji): $known. Faktyczna ilość do pobrania może być mniejsza.")
                if (bytes > budget) Text("Backup może być częściowy.", color = MaterialTheme.colorScheme.tertiary)
                if (selectedVideos.isNotEmpty()) {
                    Text("Odtwarzaj z karty (bez kopiowania)")
                    LazyColumn(Modifier.fillMaxWidth().height(170.dp)) {
                        items(shown) { item ->
                            TextButton(onClick = { playing = item }, modifier = Modifier.fillMaxWidth()) {
                                Text(item.relative, maxLines = 2)
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = page > 0, onClick = { page-- }) { Text("Wstecz") }
                        Text("${page+1}/${(selectedVideos.size+49)/50}", modifier = Modifier.weight(1f))
                        TextButton(enabled = (page+1)*50 < selectedVideos.size, onClick = { page++ }) { Text("Dalej") }
                    }
                }
            }
        } }, confirmButton = { TextButton(enabled = rows != null && filters.valid && selected.isNotEmpty() && playing == null, onClick = { confirm(selection) }) { Text("Rozpocznij backup") } },
        dismissButton = { TextButton(onClick = close) { Text("Anuluj") } })
    playing?.let { entry -> CardVideoDialog(entry.file) { playing = null } }
}

@Composable
private fun CardVideoDialog(file: File, close: () -> Unit) {
    var player by remember { mutableStateOf<VideoView?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { player?.stopPlayback() } }
    AlertDialog(onDismissRequest = close, title = { Text(file.name) }, text = {
        Column {
            if (error == null) AndroidView(factory = { ctx ->
                VideoView(ctx).apply {
                    player = this
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                    setOnErrorListener { _, _, _ -> error = "Nie można odtworzyć pliku (format, kodek lub odłączona karta)."; true }
                    setOnPreparedListener { start() }
                    setVideoURI(Uri.fromFile(file))
                }
            }, modifier = Modifier.fillMaxWidth().height(210.dp))
            else Text(error ?: "")
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Zamknij") } })
}

internal fun shareDiagnostics(context: Context, report: String) {
    val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
    val file = File(dir, "DashBackup-diagnostics.txt")
    file.writeText(report, Charsets.UTF_8)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Udostępnij raport diagnostyczny"))
}

internal fun notifyUpdate(context: Context, release: ReleaseUpdate, preferences: SharedPreferences) {
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) return
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled() || preferences.getString("notified_release_v102", "") == release.tag) return
    val channel = "dashbackup_updates"
    manager.createNotificationChannel(NotificationChannel(channel, "Aktualizacje DashBackup", NotificationManager.IMPORTANCE_DEFAULT))
    val launch = PendingIntent.getActivity(context, 102, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    manager.notify(102, Notification.Builder(context, channel).setSmallIcon(android.R.drawable.stat_sys_download_done)
        .setContentTitle("DashBackup: dostępna aktualizacja").setContentText(release.tag)
        .setContentIntent(launch).setAutoCancel(true).build())
    preferences.edit().putString("notified_release_v102", release.tag).apply()
}

@Composable
internal fun RecordingFilterControls(filters: RecordingFilters, change: (RecordingFilters) -> Unit) {
    Text("Kamery")
    CameraChoice.entries.forEach { item ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = item in filters.cameras, onCheckedChange = { checked ->
                change(filters.copy(cameras = if (checked) filters.cameras + item else filters.cameras - item))
            })
            Text(item.label)
        }
    }
    Text("Rodzaje nagrań")
    ModeChoice.entries.forEach { item ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = item in filters.modes, onCheckedChange = { checked ->
                change(filters.copy(modes = if (checked) filters.modes + item else filters.modes - item))
            })
            Text(item.label)
        }
    }
    if (!filters.valid) Text("Wybierz co najmniej jedną kamerę i jeden rodzaj.", color = MaterialTheme.colorScheme.error)
}
