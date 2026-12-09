package com.anmol.sangeet.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.system.exitProcess

@Serializable
private data class GitHubAsset(
    val name: String = "",
    val browser_download_url: String = "",
    val size: Long = -1L,
)

@Serializable
private data class GitHubRelease(
    val tag_name: String = "",
    val name: String = "",
    val body: String? = null,
    val html_url: String = "",
    val assets: List<GitHubAsset> = emptyList(),
)

data class DesktopUpdateInfo(
    val version: String,
    val changelog: String,
    val exeUrl: String?,
    val exeSizeBytes: Long,
    val sha256: String?,
    val htmlUrl: String,
)

object DesktopUpdater {
    const val CURRENT_VERSION = "1.0.0"
    private const val RELEASES_API = "https://api.github.com/repos/Vidya-Inc/Sangeet/releases?per_page=5"

    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient(OkHttp)

    fun isNewerVersion(remote: String, current: String = CURRENT_VERSION): Boolean {
        fun parts(v: String) = v.trim()
            .removePrefix("Sangeet ")
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("-")
            .split(".")
            .mapNotNull { it.trim().toIntOrNull() }
        val r = parts(remote)
        val c = parts(current)
        if (r.isEmpty() || c.isEmpty()) return false
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv > cv) return true
            if (rv < cv) return false
        }
        return false
    }

    suspend fun checkLatestRelease(): Result<DesktopUpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = client.get(RELEASES_API) {
                headers {
                    append("Accept", "application/vnd.github+json")
                    append("User-Agent", "Sangeet-Desktop")
                }
            }
            if (resp.status.value !in 200..299) {
                throw IllegalStateException("GitHub API error: HTTP ${resp.status.value}")
            }
            val releases = json.decodeFromString<List<GitHubRelease>>(resp.bodyAsText())
            val latest = releases.firstOrNull() ?: return@runCatching null
            val exeAsset = latest.assets.firstOrNull { it.name.endsWith(".exe", ignoreCase = true) }
            val shaMatch = latest.body?.let { Regex("(?i)sha256[:\\s]+([a-f0-9]{64})").find(it)?.groupValues?.getOrNull(1) }
            DesktopUpdateInfo(
                version = latest.tag_name.ifBlank { latest.name },
                changelog = latest.body.orEmpty(),
                exeUrl = exeAsset?.browser_download_url,
                exeSizeBytes = exeAsset?.size ?: -1L,
                sha256 = shaMatch,
                htmlUrl = latest.html_url,
            )
        }
    }

    suspend fun downloadAndVerifyExe(
        url: String,
        expectedSizeBytes: Long,
        expectedSha256: String?,
        onProgress: (Float) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(System.getProperty("java.io.tmpdir"), "sangeet-updates").apply { mkdirs() }
            val target = File(dir, "Sangeet-Setup.exe")
            if (target.exists()) target.delete()

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L

            client.prepareGet(url) {
                headers { append("User-Agent", "Sangeet-Desktop") }
            }.execute { resp ->
                if (resp.status.value !in 200..299) {
                    throw IllegalStateException("Download failed: HTTP ${resp.status.value}")
                }
                val total = (resp.contentLength() ?: expectedSizeBytes).coerceAtLeast(-1L)
                val channel = resp.bodyAsChannel()
                val buf = ByteArray(16 * 1024)
                target.outputStream().use { out ->
                    while (!channel.isClosedForRead) {
                        val read = channel.readAvailable(buf, 0, buf.size)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }

            if (downloaded < 4096L) {
                target.delete()
                throw IllegalStateException("Downloaded installer is empty or corrupt")
            }
            if (expectedSizeBytes > 0L && downloaded != expectedSizeBytes) {
                target.delete()
                throw IllegalStateException("Installer size mismatch ($downloaded vs $expectedSizeBytes)")
            }
            // Verify Windows PE/MZ header (0x4D 0x5A)
            val header = ByteArray(2)
            target.inputStream().use { it.read(header) }
            if (header[0] != 0x4D.toByte() || header[1] != 0x5A.toByte()) {
                target.delete()
                throw IllegalStateException("Downloaded file is not a valid Windows EXE")
            }
            if (!expectedSha256.isNullOrBlank()) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    target.delete()
                    throw IllegalStateException("Installer SHA-256 verification failed")
                }
            }
            onProgress(1f)
            target
        }
    }

    fun launchInstallerAndExit(installerFile: File) {
        ProcessBuilder(installerFile.absolutePath, "/SILENT")
            .start()
        exitProcess(0)
    }
}
