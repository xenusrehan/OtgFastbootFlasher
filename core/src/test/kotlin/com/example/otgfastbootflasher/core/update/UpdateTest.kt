package com.example.otgfastbootflasher.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateTest {
    private val repo = "rehan/OtgFastbootFlasher"
    private val base = "https://github.com/$repo/releases/download/builds"

    private val releaseJson = """
        {"url":"https://api.github.com/repos/rehan/OtgFastbootFlasher/releases/1","tag_name":"builds","name":"Build 61 (0.4.0)",
         "html_url":"https://github.com/rehan/OtgFastbootFlasher/releases/tag/builds","published_at":"2026-10-27T03:00:00Z",
         "body":"build=61\r\nversion=0.4.0\r\ncommit=abc1234\r\nsha256-debug=AAAA1111\r\nsha256-release=BBBB2222\r\n\r\n## What's new\r\nFixed the \"DATA\" reply \u00e9\r\n- more",
         "assets":[
           {"name":"otg-fastboot-flasher-0.4.0-b61-debug.apk","size":12345,"browser_download_url":"$base/otg-fastboot-flasher-0.4.0-b61-debug.apk"},
           {"name":"otg-fastboot-flasher-0.4.0-b61-release.apk","size":10000,"browser_download_url":"$base/otg-fastboot-flasher-0.4.0-b61-release.apk"},
           {"name":"SHA256SUMS.txt","size":300,"browser_download_url":"$base/SHA256SUMS.txt"}]}
    """.trimIndent()

    // ---- JSON
    @Test fun jsonParsesNestedValuesEscapesAndNumbers() {
        val v = MiniJson.parse("""{"a":[1,-2,3.5,1e2,true,false,null],"s":"q\"\\\/\n\u0041","o":{}}""") as Map<*, *>
        assertEquals(listOf(1L, -2L, 3.5, 100.0, true, false, null), v["a"])
        assertEquals("q\"\\/\nA", v["s"])
        assertEquals(emptyMap<String, Any?>(), v["o"])
    }

    @Test fun jsonRejectsBrokenInputInsteadOfGuessing() {
        for (bad in listOf("", "{", "{\"a\":}", "[1,]", "{\"a\":1}x", "\"abc", "{'a':1}", "[01x]", "\"\\q\"", "\"\\u12\"", "\"tab\there\"")) {
            assertThrows(bad, JsonException::class.java) { MiniJson.parse(bad) }
        }
    }

    @Test fun jsonLimitsDepthAndSize() {
        assertThrows(JsonException::class.java) { MiniJson.parse("[".repeat(100) + "]".repeat(100)) }
        assertThrows(JsonException::class.java) { MiniJson.parse("\"" + "a".repeat(MiniJson.MAX_CHARS) + "\"") }
        assertTrue(MiniJson.parse("[".repeat(MiniJson.MAX_DEPTH) + "]".repeat(MiniJson.MAX_DEPTH)) is List<*>)
    }

    // ---- release parsing
    @Test fun releaseIsParsedWithMetaNotesAndAssets() {
        val r = ReleaseParser.parse(releaseJson)
        assertEquals("builds", r.tag)
        assertEquals(61, r.build)
        assertEquals("0.4.0", r.versionName)
        assertEquals("abc1234", r.commit)
        assertEquals("aaaa1111", r.sha256For(debug = true))
        assertEquals("bbbb2222", r.sha256For(debug = false))
        assertEquals("## What's new\nFixed the \"DATA\" reply é\n- more", r.notes)
        assertEquals(3, r.assets.size)
    }

    @Test fun releaseWithoutTagOrWithWrongShapeIsRejected() {
        assertThrows(JsonException::class.java) { ReleaseParser.parse("[]") }
        assertThrows(JsonException::class.java) { ReleaseParser.parse("""{"name":"x"}""") }
    }

    @Test fun bodyWithoutMetaHasNoBuild() {
        val r = ReleaseParser.parse("""{"tag_name":"builds","body":"Just words\n\nmore"}""")
        assertNull(r.build)
        assertTrue(r.meta.isEmpty())
    }

    // ---- versions
    @Test fun currentBuildIsReadFromTheGitHubVersionName() {
        assertEquals(CurrentBuild("0.3.3", 58, "a1b2c3d"), CurrentBuild.parse("0.3.3+b58.a1b2c3d"))
        assertEquals(CurrentBuild("0.3.3", 7, "local"), CurrentBuild.parse("0.3.3+b7.local"))
        assertNull(CurrentBuild.parse("0.3.3").build)
        assertNull(CurrentBuild.parse("0.3.3+bxx.abc").build)
    }

    @Test fun newerBuildIsOfferedAndSameOrOlderIsNot() {
        val r = ReleaseParser.parse(releaseJson)
        assertTrue(UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b60.abc1234"), r, true, repo) is UpdateStatus.Available)
        assertEquals(UpdateStatus.UpToDate, UpdateChecker.evaluate(CurrentBuild.parse("0.4.0+b61.abc1234"), r, true, repo))
        assertEquals(UpdateStatus.UpToDate, UpdateChecker.evaluate(CurrentBuild.parse("0.4.1+b70.abc1234"), r, true, repo))
    }

    @Test fun theApkMatchingTheInstalledVariantIsChosen() {
        val r = ReleaseParser.parse(releaseJson)
        val dbg = UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b1.a"), r, true, repo) as UpdateStatus.Available
        val rel = UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b1.a"), r, false, repo) as UpdateStatus.Available
        assertTrue(dbg.asset.name.endsWith("-debug.apk") && dbg.sha256 == "aaaa1111")
        assertTrue(rel.asset.name.endsWith("-release.apk") && rel.sha256 == "bbbb2222")
        assertTrue(dbg.comparable)
    }

    @Test fun aLocalBuildWithoutBuildNumberIsOfferedButMarkedNotComparable() {
        val a = UpdateChecker.evaluate(CurrentBuild.parse("0.3.3"), ReleaseParser.parse(releaseJson), true, repo) as UpdateStatus.Available
        assertFalse(a.comparable)
    }

    @Test fun missingAssetOrBuildNumberIsAProblemNotASilentUpToDate() {
        val noDebug = ReleaseParser.parse(releaseJson.replace("-debug.apk", "-x.bin"))
        assertTrue(UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b1.a"), noDebug, true, repo) is UpdateStatus.Problem)
        val noBuild = ReleaseParser.parse(releaseJson.replace("build=61", "xbuild=61"))
        assertTrue(UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b1.a"), noBuild, true, repo) is UpdateStatus.Problem)
    }

    // ---- URL policy
    @Test fun onlyHttpsGithubReleaseFilesOfTheRepoAreTrusted() {
        assertTrue(UpdateChecker.isTrustedDownload("$base/a.apk", repo))
        assertTrue(UpdateChecker.isTrustedDownload("https://github.com/REHAN/otgfastbootflasher/releases/download/builds/a.apk", repo))
        for (bad in listOf(
            "http://github.com/$repo/releases/download/builds/a.apk",
            "https://github.com.evil.com/$repo/releases/download/builds/a.apk",
            "https://github.com@evil.com/$repo/releases/download/builds/a.apk",
            "https://evil.com/$repo/releases/download/builds/a.apk",
            "https://github.com:8443/$repo/releases/download/builds/a.apk",
            "https://github.com/other/repo/releases/download/builds/a.apk",
            "https://github.com/$repo/raw/main/a.apk",
            "https://github.com/$repo/releases/download/../../../evil/x.apk",
            "ftp://github.com/$repo/releases/download/builds/a.apk",
            "not a url",
        )) assertFalse(bad, UpdateChecker.isTrustedDownload(bad, repo))
    }

    @Test fun aTamperedAssetUrlIsNeverOffered() {
        val bad = ReleaseParser.parse(releaseJson.replace("$base/otg-fastboot-flasher-0.4.0-b61-debug.apk", "https://evil.example/x.apk"))
        assertTrue(UpdateChecker.evaluate(CurrentBuild.parse("0.3.3+b1.a"), bad, true, repo) is UpdateStatus.Problem)
    }

    @Test fun repositoryNamesAreValidatedBeforeBuildingAnyAddress() {
        assertTrue(UpdateChecker.isValidRepo("rehan/OtgFastbootFlasher"))
        for (bad in listOf("", "rehan", "a/b/c", "/x/y", "a b/c", "a/b?x=1", "../x", "a/..", "a#b/c")) assertFalse(bad, UpdateChecker.isValidRepo(bad))
        assertEquals("https://api.github.com/repos/rehan/OtgFastbootFlasher/releases/tags/builds", UpdateChecker.releaseApiUrl(repo))
        assertThrows(IllegalArgumentException::class.java) { UpdateChecker.releaseApiUrl("a/../b") }
    }
}
