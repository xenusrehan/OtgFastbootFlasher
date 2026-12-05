package com.example.otgfastbootflasher.data

import android.os.SystemClock
import com.example.otgfastbootflasher.core.update.JsonException
import com.example.otgfastbootflasher.core.update.MiniJson
import com.example.otgfastbootflasher.core.update.ReleaseInfo
import com.example.otgfastbootflasher.core.update.ReleaseParser
import com.example.otgfastbootflasher.core.update.UpdateChecker
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class UpdateFetchException(message: String) : Exception(message)
class UpdateDownloadCancelledException : Exception("Download cancelled.")

/**
 * Reads the CI-published GitHub release for the configured repository and downloads verified update APKs in-app.
 * This is the ONLY network code in the app: no device identifier, account, or token is ever sent.
 */
class UpdateRepository {
    companion object {
        private const val MAX_REDIRECTS = 5
        private const val MAX_APK_BYTES = 100L * 1024L * 1024L
        private const val PROGRESS_INTERVAL_MS = 120L
    }

    fun fetchLatest(repo: String): ReleaseInfo {
        val conn = URL(UpdateChecker.releaseApiUrl(repo)).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "OtgFastbootFlasher-update-check")
            val code = conn.responseCode
            when {
                code == 404 -> throw UpdateFetchException("GitHub found no published build for $repo. Either nothing has been published yet, or the repository is private (this app sends no login, so it can only read a public repository).")
                code == 403 || code == 429 -> throw UpdateFetchException("GitHub refused the request (HTTP $code), probably a rate limit. Try again later.")
                code !in 200..299 -> throw UpdateFetchException("GitHub answered HTTP $code.")
            }
            val text = conn.inputStream.use { readCapped(it) }
            return try {
                ReleaseParser.parse(text)
            } catch (e: JsonException) {
                throw UpdateFetchException("GitHub's answer could not be read: ${e.message}")
            }
        } catch (e: IOException) {
            throw UpdateFetchException("No connection to GitHub (${e.message ?: e.javaClass.simpleName}).")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Downloads a GitHub release APK into [destFile], following HTTPS-only redirects (GitHub CDN),
     * reporting live progress, and verifying [expectedSha256] when supplied (a null or blank value skips the check).
     */
    fun downloadApk(
        url: String,
        repo: String,
        destFile: File,
        expectedSha256: String?,
        cancelled: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
    ): File {
        if (!UpdateChecker.isTrustedDownload(url, repo)) {
            throw UpdateFetchException("Refused to download from untrusted URL.")
        }
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        if (partFile.exists()) partFile.delete()

        var currentUrl = URL(url)
        var conn: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                if (cancelled()) throw UpdateDownloadCancelledException()
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
                    throw UpdateFetchException("Refused non-HTTPS redirect during APK download.")
                }
                val c = (currentUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "OtgFastbootFlasher-updater")
                }
                conn = c
                val code = c.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = c.getHeaderField("Location")
                        ?: throw UpdateFetchException("GitHub redirect did not include a target address.")
                    c.disconnect()
                    conn = null
                    hops += 1
                    if (hops > MAX_REDIRECTS) throw UpdateFetchException("Too many redirects while downloading APK.")
                    // Only the first address is checked against isTrustedDownload. Redirect targets (GitHub's CDN) are
                    // trusted because GitHub issues them; they only have to be https.
                    currentUrl = URL(currentUrl, location)
                    continue
                }
                if (code !in 200..299) {
                    throw UpdateFetchException("Download failed with HTTP $code.")
                }
                val total = c.contentLengthLong
                if (total > MAX_APK_BYTES) {
                    throw UpdateFetchException("APK size exceeds safety limit.")
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastReport = 0L
                c.inputStream.use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            if (cancelled()) throw UpdateDownloadCancelledException()
                            val n = input.read(buf)
                            if (n < 0) break
                            downloaded += n
                            if (downloaded > MAX_APK_BYTES) {
                                throw UpdateFetchException("APK download exceeded safety limit.")
                            }
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                                lastReport = now
                                onProgress(downloaded, total)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(downloaded, if (total > 0L) total else downloaded)

                if (!expectedSha256.isNullOrBlank()) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                        partFile.delete()
                        throw UpdateFetchException("Downloaded APK checksum mismatch; file was discarded.")
                    }
                }

                if (destFile.exists()) destFile.delete()
                if (!partFile.renameTo(destFile)) {
                    partFile.delete()
                    throw UpdateFetchException("Could not finalize downloaded APK file.")
                }
                return destFile
            }
        } catch (e: UpdateDownloadCancelledException) {
            partFile.delete()
            throw e
        } catch (e: UpdateFetchException) {
            partFile.delete()
            throw e
        } catch (e: IOException) {
            partFile.delete()
            throw UpdateFetchException("Download interrupted (${e.message ?: e.javaClass.simpleName}).")
        } finally {
            conn?.disconnect()
        }
    }

    private fun readCapped(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > MiniJson.MAX_CHARS) throw UpdateFetchException("GitHub's answer was unexpectedly large and was ignored.")
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
