package com.example.update

import android.app.DownloadManager
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Base64
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONObject

object AppUpdateManager {
    private const val RELEASE_API = "https://api.github.com/repos/andikune-ux/dev.andikune-apps/releases?per_page=100&page=1"
    private const val RELEASE_PAGE = "https://github.com/andikune-ux/dev.andikune-apps/releases"
    private const val PREFS = "nsio_app_updates"
    private const val KEY_DOWNLOAD_ID = "download_id"
    private const val KEY_VERSION = "download_version"
    private const val KEY_SKIPPED_VERSION = "skipped_version"
    private const val MAX_APK_SIZE = 512L * 1024L * 1024L

    data class Release(
        val available: Boolean,
        val currentVersion: String,
        val latestVersion: String,
        val downloadUrl: String?,
        val assetName: String?,
        val assetSize: Long,
        val notes: String,
        val releasePage: String,
        val error: String? = null
    )

    data class DownloadedApk(val fileName: String, val version: String, val sizeBytes: Long, val lastModified: Long, val isInstallable: Boolean)

    data class DownloadState(
        val status: Int,
        val progress: Int,
        val reason: Int = 0
    )

    enum class InstallResult { OPENED, PERMISSION_REQUIRED, INVALID_APK, FAILED }

    internal const val UPDATE_DIRECTORY_RELATIVE_PATH = "NSiO/Pembaruan Aplikasi"
    fun hasUpdateStorageAccess(context: Context): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    fun storagePermissionIntent(context: Context): Intent = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
    else Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS))
        .setData(Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun updateDirectory(context: Context): File = File(Environment.getExternalStorageDirectory(), UPDATE_DIRECTORY_RELATIVE_PATH)

    fun listDownloadedApks(context: Context): List<DownloadedApk> {
        if (!hasUpdateStorageAccess(context)) return emptyList()
        return updateDirectory(context).listFiles().orEmpty().asSequence()
            .filter { it.isFile && it.name.startsWith("NSiO-update-") && it.extension.equals("apk", true) }
            .mapNotNull { file ->
                val version = file.name.removePrefix("NSiO-update-").removeSuffix(".apk")
                if (version.isBlank()) null
                else DownloadedApk(file.name, version, file.length(), file.lastModified(), isInstallableDownloadedApk(context, file))
            }.sortedByDescending { it.lastModified }.toList()
    }

    fun deleteDownloadedApk(context: Context, fileName: String): Boolean {
        if (!hasUpdateStorageAccess(context) || !fileName.startsWith("NSiO-update-") ||
            !fileName.endsWith(".apk", true) || fileName.contains('/')) return false
        val directory = updateDirectory(context).canonicalFile
        val file = File(directory, fileName).canonicalFile
        return file.parentFile == directory && file.isFile && file.delete()
    }

    private fun isInstallableDownloadedApk(context: Context, file: File): Boolean {
        if (!file.isFile || file.length() < 256 * 1024L || file.length() > MAX_APK_SIZE) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) == 4 } && header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte() &&
                isCompatiblePackage(context, file, file.name.removePrefix("NSiO-update-").removeSuffix(".apk"), false)
        }.getOrDefault(false)
    }

    private fun migrateLegacyDownloads(context: Context, destination: File) {
        val legacy = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return
        if (legacy.canonicalFile == destination.canonicalFile || !legacy.isDirectory) return
        legacy.listFiles().orEmpty().filter { it.isFile && it.name.startsWith("NSiO-update-") && it.extension.equals("apk", true) }
            .forEach { old -> val target = File(destination, old.name); if (!target.exists() && runCatching { old.copyTo(target, false) }.isSuccess) old.delete() }
    }

    suspend fun checkLatest(): Release = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val current = BuildConfig.VERSION_NAME
        val connection = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            useCaches = false
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("Pragma", "no-cache")
            setRequestProperty("User-Agent", "NSiO-Android-Updater")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val responseCode = connection.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                val apiError = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                // GitHub's unauthenticated Releases API is rate-limited. When it
                // returns 403/429, resolve the same public latest release page instead
                // of making users wait for the API quota to reset.
                if (responseCode == 403 || responseCode == 429 || responseCode >= 500) {
                    fetchLatestFromReleasePage(current)?.let { return@withContext it }
                }
                val detail = apiError.take(240).takeIf { it.isNotBlank() }
                throw IllegalStateException(
                    "GitHub merespons HTTP $responseCode" +
                        (detail?.let { ": $it" } ?: "")
                )
            }
            val releases = org.json.JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
            val json = selectLatestStableRelease(releases)
                ?: throw IllegalStateException("Belum ada rilis stabil NSiO dengan format versi yang valid")
            val tag = json.optString("tag_name").trim()
            val latest = normalizeVersionTag(tag)
            require(parseVersion(current) != null) { "Versi aplikasi terpasang tidak valid: $current" }
            val assets = json.optJSONArray("assets")
            val apks = (0 until (assets?.length() ?: 0))
                .mapNotNull { assets?.optJSONObject(it) }
                .filter { it.optString("name").endsWith(".apk", ignoreCase = true) }
            val newer = compareVersions(latest, current) > 0
            if (newer && apks.size != 1) {
                throw IllegalStateException("Rilis harus menyediakan tepat satu file APK; ditemukan ${apks.size}")
            }
            val asset = apks.singleOrNull()
            val url = asset?.optString("browser_download_url")?.takeIf(::isTrustedReleaseUrl)
            if (newer && url == null) throw IllegalStateException("Tautan APK rilis tidak valid atau tidak tersedia")
            val size = asset?.optLong("size") ?: 0L
            if (newer && (size <= 0L || size > MAX_APK_SIZE)) {
                throw IllegalStateException("Ukuran APK rilis tidak valid")
            }
            Release(
                available = newer,
                currentVersion = current,
                latestVersion = latest,
                downloadUrl = url,
                assetName = asset?.optString("name"),
                assetSize = size,
                notes = json.optString("body").trim().ifBlank { "Tidak ada catatan pembaruan." },
                releasePage = json.optString("html_url").takeIf { it.startsWith("https://github.com/andikune-ux/dev.andikune-apps/releases/") }
                    ?: "https://github.com/andikune-ux/dev.andikune-apps/releases"
            )
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Fallback that does not consume the GitHub REST API quota. The public
     * /releases/latest page identifies the latest stable tag; release APK names
     * follow the immutable NSiO-${tag}.apk convention.
     */
    private fun fetchLatestFromReleasePage(current: String): Release? {
        val pageConnection = (URL(RELEASE_PAGE).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "text/html")
            setRequestProperty("User-Agent", "NSiO-Android-Updater")
            setRequestProperty("Cache-Control", "no-cache")
        }
        val html = try {
            if (pageConnection.responseCode != HttpURLConnection.HTTP_OK) return null
            pageConnection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            pageConnection.disconnect()
        }
        val tag = extractLatestReleaseTag(html) ?: return null
        val latest = normalizeVersionTag(tag)
        if (parseVersion(latest) == null || parseVersion(current) == null) return null
        val assetTag = tag.removePrefix("nsio-")
        val assetName = "NSiO-$assetTag.apk"
        val downloadUrl = "https://github.com/andikune-ux/dev.andikune-apps/releases/download/$tag/$assetName"
        if (!isTrustedReleaseUrl(downloadUrl)) return null
        val size = fetchReleaseAssetSize(downloadUrl)
        if (size <= 0L || size > MAX_APK_SIZE) return null
        val releasePage = "https://github.com/andikune-ux/dev.andikune-apps/releases/tag/$tag"
        return Release(
            available = compareVersions(latest, current) > 0,
            currentVersion = current,
            latestVersion = latest,
            downloadUrl = downloadUrl,
            assetName = assetName,
            assetSize = size,
            notes = "Rilis stabil terbaru NSiO.",
            releasePage = releasePage
        )
    }

    internal fun extractLatestReleaseTag(html: String): String? {
        val patterns = listOf(
            Regex("""/andikune-ux/dev.andikune-apps/releases/tag/([^/"'?#]+)"""),
            Regex("""https://github\\.com/andikune-ux/dev.andikune-apps/releases/tag/([^/"'?#]+)""")
        )
        return patterns.asSequence()
            .flatMap { it.findAll(html).asSequence() }
            .mapNotNull { it.groupValues.getOrNull(1) }
            .firstOrNull { it.startsWith("nsio-v.") }
    }

    private fun fetchReleaseAssetSize(downloadUrl: String): Long {
        val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "NSiO-Android-Updater")
        }
        return try {
            if (connection.responseCode !in 200..299) 0L
            else connection.getHeaderFieldLong("Content-Length", -1L)
        } finally {
            connection.disconnect()
        }
    }

    fun startDownload(context: Context, release: Release): Long {
        val url = release.downloadUrl?.takeIf(::isTrustedReleaseUrl)
            ?: throw IllegalArgumentException("Tautan APK tidak tepercaya")
        check(hasUpdateStorageAccess(context)) { "Izinkan akses semua file untuk menyimpan APK ke Penyimpanan Internal/NSiO/Pembaruan Aplikasi." }
        check(Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) { "Penyimpanan internal tidak tersedia." }
        val version = release.latestVersion
        val fileName = "NSiO-update-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk"
        val directory = updateDirectory(context)
        if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("Folder NSiO/Pembaruan Aplikasi tidak dapat dibuat")
        migrateLegacyDownloads(context, directory)
        val temporaryDirectory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("Folder sementara unduhan aplikasi tidak tersedia")
        if (!temporaryDirectory.exists() && !temporaryDirectory.mkdirs()) {
            throw IllegalStateException("Folder sementara unduhan tidak dapat dibuat")
        }
        val temporaryFile = File(temporaryDirectory, fileName)
        temporaryFile.takeIf { it.exists() }?.delete()
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle("Pembaruan NSiO $version")
            setDescription("Mengunduh paket instalasi NSiO")
            setMimeType("application/vnd.android.package-archive")
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(false)
            setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val id = manager.enqueue(request)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_DOWNLOAD_ID, id)
            .putString(KEY_VERSION, version)
            .apply()
        return id
    }

    fun pendingDownloadId(context: Context): Long? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_DOWNLOAD_ID, -1L).takeIf { it > 0L }

    fun pendingVersion(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_VERSION, null)

    fun clearPending(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_DOWNLOAD_ID).remove(KEY_VERSION).apply()
    }

    fun skipVersion(context: Context, version: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SKIPPED_VERSION, version).apply()
    }

    fun skippedVersion(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SKIPPED_VERSION, null)

    fun cancelDownload(context: Context, id: Long): Boolean {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.remove(id) > 0
    }

    fun queryDownload(context: Context, id: Long): DownloadState? {
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor = manager.query(DownloadManager.Query().setFilterById(id)) ?: return null
        cursor.use {
            if (!it.moveToFirst()) return null
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val reason = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            val total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val downloaded = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val progress = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
            return DownloadState(status, progress, reason)
        }
    }

    fun finalizeDownloadedApk(context: Context, version: String): Boolean {
        if (!hasUpdateStorageAccess(context)) return false
        val fileName = "NSiO-update-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk"
        val temporaryDirectory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
        val temporaryFile = File(temporaryDirectory, fileName)
        val destinationDirectory = updateDirectory(context)
        if (!destinationDirectory.exists() && !destinationDirectory.mkdirs()) return false
        val destination = File(destinationDirectory, fileName)
        if (!temporaryFile.isFile || temporaryFile.length() < 256 * 1024L || temporaryFile.length() > MAX_APK_SIZE) return false
        return runCatching {
            temporaryFile.copyTo(destination, overwrite = true)
            val copied = destination.isFile && destination.length() == temporaryFile.length()
            if (copied) temporaryFile.delete()
            copied
        }.getOrDefault(false)
    }

    fun isDownloadedApkValid(context: Context, version: String): Boolean {
        val file = downloadedFile(context, version)
        if (!file.isFile || file.length() < 256 * 1024L || file.length() > MAX_APK_SIZE) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { it.read(header) == 4 } &&
                header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() && header[3] == 0x04.toByte() &&
                isCompatiblePackage(context, file, version, true)
        }.getOrDefault(false)
    }

    private fun downloadedFile(context: Context, version: String): File {
        val fileName = "NSiO-update-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk"
        return File(updateDirectory(context), fileName)
    }

    private fun isCompatiblePackage(context: Context, apk: File, expectedVersion: String, requireNewer: Boolean): Boolean {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
        if (archive.packageName != BuildConfig.APPLICATION_ID || archive.versionName != expectedVersion) return false
        val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, flags)
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) archive.longVersionCode else archive.versionCode.toLong()
        val installedCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installed.longVersionCode else installed.versionCode.toLong()
        if (requireNewer && archiveCode <= installedCode) return false
        return signerHashes(archive) == signerHashes(installed) && signerHashes(archive).isNotEmpty()
    }

    private fun signerHashes(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION") info.signatures
        } ?: return emptySet()
        return signatures.map { signature ->
            Base64.encodeToString(
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()),
                Base64.NO_WRAP
            )
        }.toSet()
    }

    fun install(context: Context, version: String): InstallResult =
        installDownloadedApk(context, "NSiO-update-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk")

    fun installDownloadedApk(context: Context, fileName: String): InstallResult {
        if (!hasUpdateStorageAccess(context) || !fileName.startsWith("NSiO-update-") ||
            !fileName.endsWith(".apk", true) || fileName.contains('/')) return InstallResult.INVALID_APK
        val directory = updateDirectory(context).canonicalFile
        val file = File(directory, fileName).canonicalFile
        if (file.parentFile != directory || !isInstallableDownloadedApk(context, file)) return InstallResult.INVALID_APK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permissionIntent = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching {
                context.startActivity(permissionIntent)
                InstallResult.PERMISSION_REQUIRED
            }.getOrDefault(InstallResult.FAILED)
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.ota.fileprovider", file)
            context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            InstallResult.OPENED
        }.getOrDefault(InstallResult.FAILED)
    }

    internal fun isTrustedReleaseUrl(raw: String): Boolean {
        val url = runCatching { URL(raw) }.getOrNull() ?: return false
        return url.protocol.equals("https", true) &&
            (url.port == -1 || url.port == 443) &&
            url.userInfo.isNullOrEmpty() &&
            url.host.equals("github.com", true) &&
            url.path.startsWith("/andikune-ux/dev.andikune-apps/releases/download/nsio-v.")
    }

    internal fun selectLatestStableRelease(releases: org.json.JSONArray): JSONObject? {
        var selected: JSONObject? = null
        var selectedVersion: String? = null
        for (index in 0 until releases.length()) {
            val candidate = releases.optJSONObject(index) ?: continue
            if (candidate.optBoolean("draft") || candidate.optBoolean("prerelease")) continue
            val rawTag = candidate.optString("tag_name").trim()
            if (!rawTag.startsWith("nsio-v.")) continue
            val version = normalizeVersionTag(rawTag)
            if (parseVersion(version) == null) continue
            val currentBest = selectedVersion
            if (currentBest == null || compareVersions(version, currentBest) > 0) {
                selected = candidate
                selectedVersion = version
            }
        }
        return selected
    }

    internal fun normalizeVersionTag(value: String): String =
        value.trim().removePrefix("nsio-").removePrefix("v.").removePrefix("V.").removePrefix("v").removePrefix("V")

    internal fun parseVersion(value: String): List<Int>? {
        val normalized = normalizeVersionTag(value)
        if (!normalized.matches(Regex("\\d+(\\.\\d+)*"))) return null
        return normalized.split(".").map { it.toIntOrNull() ?: return null }
    }

    internal fun compareVersions(first: String, second: String): Int {
        val a = parseVersion(first) ?: return -1
        val b = parseVersion(second) ?: return 1
        for (index in 0 until maxOf(a.size, b.size)) {
            val left = a.getOrElse(index) { 0 }
            val right = b.getOrElse(index) { 0 }
            if (left != right) return left.compareTo(right)
        }
        return 0
    }
}
