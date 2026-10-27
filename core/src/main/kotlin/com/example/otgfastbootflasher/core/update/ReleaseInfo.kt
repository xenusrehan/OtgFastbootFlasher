package com.example.otgfastbootflasher.core.update

data class ReleaseAsset(val name: String, val url: String, val size: Long)

/**
 * The GitHub release the CI publishes on every push. Its body starts with machine-readable `key=value` lines
 * (build, version, commit, sha256-debug, sha256-release), then a blank line, then human release notes.
 */
data class ReleaseInfo(
    val tag: String,
    val title: String?,
    val body: String,
    val pageUrl: String?,
    val publishedAt: String?,
    val assets: List<ReleaseAsset>,
) {
    val meta: Map<String, String> by lazy {
        val m = LinkedHashMap<String, String>()
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) break
            val i = line.indexOf('=')
            if (i <= 0 || !META_KEY.matches(line.substring(0, i))) break
            m[line.substring(0, i)] = line.substring(i + 1).trim()
        }
        m
    }
    val build: Int? get() = meta["build"]?.toIntOrNull()
    val versionName: String? get() = meta["version"]
    val commit: String? get() = meta["commit"]

    /** Human notes: everything after the machine-readable block. */
    val notes: String get() {
        val lines = body.lines()
        val firstBlank = lines.indexOfFirst { it.isBlank() }
        return if (firstBlank < 0) "" else lines.drop(firstBlank + 1).joinToString("\n").trim()
    }

    fun sha256For(debug: Boolean): String? = meta[if (debug) "sha256-debug" else "sha256-release"]?.lowercase()

    companion object {
        private val META_KEY = Regex("[a-z0-9][a-z0-9-]{0,31}")
    }
}

object ReleaseParser {
    fun parse(json: String): ReleaseInfo {
        val root = MiniJson.parse(json) as? Map<*, *> ?: throw JsonException("The release document is not a JSON object")
        val tag = root["tag_name"] as? String ?: throw JsonException("The release has no tag_name")
        val assets = (root["assets"] as? List<*>).orEmpty().mapNotNull { a ->
            val m = a as? Map<*, *> ?: return@mapNotNull null
            val name = m["name"] as? String ?: return@mapNotNull null
            val url = m["browser_download_url"] as? String ?: return@mapNotNull null
            ReleaseAsset(name, url, (m["size"] as? Long) ?: 0L)
        }
        return ReleaseInfo(
            tag = tag,
            title = root["name"] as? String,
            body = (root["body"] as? String).orEmpty().replace("\r\n", "\n"),
            pageUrl = root["html_url"] as? String,
            publishedAt = root["published_at"] as? String,
            assets = assets,
        )
    }
}
