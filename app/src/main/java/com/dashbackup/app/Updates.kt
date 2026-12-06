package com.dashbackup.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.Locale

internal data class ReleaseUpdate(val tag: String, val notes: String, val url: String, val size: Long, val sha: String, val code: Long)
private val repoPattern = Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")
internal fun validRepo(repo: String) = repoPattern.matches(repo) && repo.substringAfter('/') !in listOf(".", "..")
@Suppress("DEPRECATION")
internal fun installedVersion(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
@Suppress("DEPRECATION")
private fun installedCode(context: Context): Long = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
private const val MAX_APK = 200L * 1024 * 1024
private val shaPattern = Regex("[a-f0-9]{64}")
private fun trustedUrl(url: URL): Boolean = url.protocol == "https" && url.userInfo == null && (url.port == -1 || url.port == 443) && (url.host.lowercase(Locale.ROOT) in setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"))
private fun connection(initial: String): HttpURLConnection {
    var url = URL(initial)
    repeat(6) {
        check(trustedUrl(url)) { "Nieprawidłowy adres aktualizacji." }
        val c = url.openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "DashBackup-Updater")
        c.setRequestProperty("Accept", if (url.host == "api.github.com") "application/vnd.github+json" else "application/octet-stream")
        try {
            val status = c.responseCode
            if (status in listOf(301, 302, 303, 307, 308)) {
                val location = c.getHeaderField("Location") ?: error("Brak adresu przekierowania.")
                url = URL(url, location); c.disconnect()
            } else {
                check(status == 200) { if (status == 404) "Nie znaleziono publicznego wydania GitHub." else "GitHub HTTP $status" }
                return c
            }
        } catch (e: Exception) { c.disconnect(); throw e }
    }
    error("Za dużo przekierowań.")
}
private fun readText(url: String, limit: Int): String {
    val c = connection(url)
    try {
        return c.inputStream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                check(out.size() + n <= limit) { "Za duża odpowiedź serwera." }
                out.write(buffer, 0, n)
            }
            out.toString("UTF-8")
        }
    } finally { c.disconnect() }
}
internal fun checkRelease(context: Context, repo: String): ReleaseUpdate? {
    check(validRepo(repo)) { "Wpisz właściciel/repozytorium (publiczne)." }
    val json = JSONObject(readText("https://api.github.com/repos/$repo/releases/latest", 512 * 1024))
    check(!json.optBoolean("draft") && !json.optBoolean("prerelease")) { "Brak stabilnego wydania." }
    val tag = json.getString("tag_name")
    check(Regex("v[0-9]+\\.[0-9]+\\.[0-9]+").matches(tag)) { "Nieobsługiwana nazwa wydania." }
    val assets = json.getJSONArray("assets")
    fun asset(name: String): JSONObject = (0 until assets.length()).map { assets.getJSONObject(it) }.singleOrNull { it.optString("name") == name } ?: error("Brak pliku $name w wydaniu $tag.")
    fun assetUrl(a: JSONObject, name: String): String {
        val url = a.getString("browser_download_url")
        check(url.equals("https://github.com/$repo/releases/download/$tag/$name", ignoreCase = true)) { "Nieprawidłowy adres pliku wydania." }
        return url
    }
    val manifest = JSONObject(readText(assetUrl(asset("update.json"), "update.json"), 8192))
    val code = manifest.getLong("versionCode")
    check(manifest.getString("versionName") == tag.removePrefix("v") && manifest.getString("packageName") == context.packageName) { "Niezgodne metadane aktualizacji." }
    if (code <= installedCode(context)) return null
    val apk = asset("DashBackup.apk")
    val sha = manifest.getString("sha256").lowercase(Locale.ROOT)
    val size = apk.getLong("size")
    check(shaPattern.matches(sha) && size in 1..MAX_APK && size == manifest.getLong("size")) { "Nieprawidłowe metadane APK." }
    val digest = apk.optString("digest")
    if (digest.startsWith("sha256:")) check(digest.substringAfter(':').equals(sha, true)) { "Niezgodny hash GitHub." }
    return ReleaseUpdate(tag, json.optString("body").take(4000), assetUrl(apk, "DashBackup.apk"), size, sha, code)
}
private fun digestHex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
@Suppress("DEPRECATION")
private fun verifyApk(context: Context, file: File, release: ReleaseUpdate) {
    val pm = context.packageManager
    val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val apk = pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES) ?: error("Nie można odczytać APK.")
    check(apk.packageName == installed.packageName && apk.longVersionCode == release.code && apk.versionName == release.tag.removePrefix("v") && apk.longVersionCode > installed.longVersionCode) { "Niezgodny pakiet lub wersja APK." }
    fun signers(info: android.content.pm.PackageInfo): Set<String> = info.signingInfo?.apkContentsSigners?.map { digestHex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }?.toSet().orEmpty()
    val expected = signers(installed)
    check(expected.isNotEmpty() && expected == signers(apk)) { "Inny podpis APK. Nie odinstalowuj aplikacji! Sprawdź klucz podpisujący." }
}
private suspend fun downloadApk(context: Context, release: ReleaseUpdate, progress: suspend (Int) -> Unit): File {
    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
    val part = File(dir, "download.part")
    val apk = File(dir, "DashBackup.apk")
    part.delete(); apk.delete()
    check(dir.usableSpace >= release.size + 100_000_000L) { "Za mało miejsca na aktualizację." }
    val digest = MessageDigest.getInstance("SHA-256")
    val c = connection(release.url)
    try {
        var total = 0L; var last = -1
        c.inputStream.use { input ->
            part.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    check(total <= release.size) { "APK większy niż deklarowany." }
                    out.write(buffer, 0, n); digest.update(buffer, 0, n)
                    val pct = (total * 100 / release.size).toInt()
                    if (pct != last) { last = pct; progress(pct) }
                }
                out.fd.sync()
            }
        }
        check(total == release.size && digestHex(digest.digest()) == release.sha) { "Błąd integralności SHA-256." }
        check(part.renameTo(apk)) { "Nie można zapisać APK." }
        verifyApk(context, apk, release)
        return apk
    } catch (e: Exception) { apk.delete(); throw e }
    finally { c.disconnect(); part.delete() }
}
private fun installApk(context: Context, file: File, release: ReleaseUpdate): Boolean {
    check(file.isFile) { "Pobierz APK ponownie." }
    verifyApk(context, file, release)
    if (!context.packageManager.canRequestPackageInstalls()) {
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
        return false
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    return true
}
@Composable
internal fun UpdateDialog(context: Context, repo: String, initial: ReleaseUpdate?, onRepo: (String) -> Unit, onRelease: (ReleaseUpdate?) -> Unit, onBusy: (Boolean) -> Unit, close: () -> Unit) {
    var draft by remember { mutableStateOf(repo) }
    var release by remember { mutableStateOf(initial) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var percent by remember { mutableIntStateOf(-1) }
    var downloaded by remember { mutableStateOf<File?>(null) }
    val scope = rememberCoroutineScope()
    fun task(block: suspend () -> Unit) {
        busy = true; onBusy(true); message = ""
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.localizedMessage ?: "Błąd aktualizacji." }
            finally { busy = false; onBusy(false); percent = -1 }
        }
    }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("Aktualizacje DashBackup") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Zainstalowano ${installedVersion(context)}")
            OutlinedTextField(draft, { draft = it.trim(); release = null; downloaded = null }, enabled = !busy, singleLine = true, label = { Text("GitHub: właściciel/repo") }, modifier = Modifier.fillMaxWidth())
            Text("Publiczne repozytorium z wydaniami. Nie wpisuj tokenów ani haseł.")
            Button(enabled = !busy && validRepo(draft), onClick = {
                onRepo(draft); downloaded = null; release = null
                task { release = withContext(Dispatchers.IO) { checkRelease(context, draft) }; onRelease(release); message = if (release == null) "Masz aktualną wersję." else "Dostępna aktualizacja." }
            }) { Text("Sprawdź aktualizacje") }
            release?.let { row ->
                Text("Wydanie ${row.tag} • ${row.size / 1_000_000} MB")
                Text(row.notes)
                Button(enabled = !busy, onClick = {
                    task {
                        val existing = downloaded?.takeIf { it.isFile }
                        val file = existing ?: withContext(Dispatchers.IO) { downloadApk(context, row) { p -> withContext(Dispatchers.Main) { percent = p } } }
                        downloaded = file
                        message = if (installApk(context, file, row)) "Potwierdź instalację w Androidzie." else "Zezwól na instalowanie z DashBackup, wróć i kliknij Zainstaluj."
                    }
                }) { Text(if (downloaded == null) "Pobierz i zainstaluj" else "Zainstaluj") }
            }
            if (busy) { if (percent >= 0) { LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth()); Text("$percent%") } else CircularProgressIndicator() }
            if (message.isNotBlank()) Text(message)
        } }, confirmButton = { TextButton(enabled = !busy, onClick = close) { Text("Zamknij") } })
}
