package com.example.otgfastbootflasher.data

import com.example.otgfastbootflasher.core.update.JsonException
import com.example.otgfastbootflasher.core.update.MiniJson
import com.example.otgfastbootflasher.core.update.ReleaseInfo
import com.example.otgfastbootflasher.core.update.ReleaseParser
import com.example.otgfastbootflasher.core.update.UpdateChecker
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class UpdateFetchException(message: String) : Exception(message)

/**
 * Reads the CI-published GitHub release for the configured repository. This is the ONLY network code in the app.
 * It makes one HTTPS GET to api.github.com, sends no device information, no account and no token, follows no
 * redirects, and reads at most [MiniJson.MAX_CHARS] characters. Downloading the APK is left to the browser.
 */
class UpdateRepository {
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
