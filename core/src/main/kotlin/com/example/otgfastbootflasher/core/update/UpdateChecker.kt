package com.example.otgfastbootflasher.core.update

import java.net.URI

/** The build this APK was made from. GitHub builds are named `<version>+b<run>.<sha>`; local builds have no suffix. */
data class CurrentBuild(val versionName: String, val build: Int?, val sha: String?) {
    companion object {
        private val GITHUB_NAME = Regex("^(.+?)\\+b(\\d{1,9})\\.([0-9a-fA-F]{1,40}|local)$")
        fun parse(versionName: String): CurrentBuild {
            val m = GITHUB_NAME.matchEntire(versionName) ?: return CurrentBuild(versionName, null, null)
            return CurrentBuild(m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3])
        }
    }
}

sealed class UpdateStatus {
    data object UpToDate : UpdateStatus()
    data class Available(
        val build: Int,
        val versionName: String?,
        val commit: String?,
        val asset: ReleaseAsset,
        val sha256: String?,
        val notes: String,
        val pageUrl: String?,
        /** False when this APK has no build number (built locally), so "newer" cannot be established. */
        val comparable: Boolean,
    ) : UpdateStatus()
    data class Problem(val message: String) : UpdateStatus()
}

object UpdateChecker {
    /** The fixed tag the CI publishes under. */
    const val RELEASE_TAG = "builds"
    private val REPO = Regex("[A-Za-z0-9_.-]{1,39}/[A-Za-z0-9_.-]{1,100}")

    fun isValidRepo(repo: String) = REPO.matches(repo) && !repo.startsWith("/") && !repo.contains("..")

    fun releaseApiUrl(repo: String): String {
        require(isValidRepo(repo)) { "Invalid repository" }
        return "https://api.github.com/repos/$repo/releases/tags/$RELEASE_TAG"
    }

    /** Only https downloads from github.com/<repo>/releases/download/ are ever offered. Never http, never another host. */
    fun isTrustedDownload(url: String, repo: String): Boolean {
        if (!isValidRepo(repo)) return false
        val uri = try { URI(url) } catch (e: Exception) { return false }
        if (uri.scheme != "https" || uri.userInfo != null || uri.port != -1) return false
        if (uri.host != "github.com") return false
        val path = uri.rawPath ?: return false
        return path.startsWith("/$repo/releases/download/", ignoreCase = true) && !path.contains("..")
    }

    fun evaluate(current: CurrentBuild, release: ReleaseInfo, debugVariant: Boolean, repo: String): UpdateStatus {
        val remote = release.build ?: return UpdateStatus.Problem("The release does not state a build number, so it cannot be compared.")
        val suffix = if (debugVariant) "-debug.apk" else "-release.apk"
        val asset = release.assets.firstOrNull { it.name.endsWith(suffix) }
            ?: return UpdateStatus.Problem("Build $remote has no ${if (debugVariant) "debug" else "release"} APK attached.")
        if (!isTrustedDownload(asset.url, repo)) return UpdateStatus.Problem("The download address is not an https GitHub release file of $repo, so it was not offered.")
        val comparable = current.build != null
        if (comparable && remote <= current.build!!) return UpdateStatus.UpToDate
        return UpdateStatus.Available(remote, release.versionName, release.commit, asset, release.sha256For(debugVariant), release.notes, release.pageUrl, comparable)
    }
}
