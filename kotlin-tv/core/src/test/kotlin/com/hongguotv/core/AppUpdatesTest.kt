package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class AppUpdatesTest {
    private val bytes = "signed-apk-test-bytes".toByteArray()
    private fun json() = JSONObject().put("schema", 1).put("packageName", "com.x.hongguotv")
        .put("versionCode", 10001).put("versionName", "0.9.0+1").put("minSdk", 26).put("tag", "hongguotv-v0.9.0+1")
        .put("apk", JSONObject().put("name", "HongguoTV-0.9.0-build.1.apk").put("size", bytes.size)
            .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }))
    private fun update() = AppUpdate.parse(json().toString())
    private fun withFile(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("update-test").toFile()
        try { block(File(dir, "update.apk")) } finally { dir.deleteRecursively() }
    }
    @Test fun onlyHigherCompatibleVersionsAreUpdates() {
        val update = update()
        assertTrue(update.newerThan(9, 26)); assertFalse(update.newerThan(10001, 36)); assertFalse(update.newerThan(10002, 36)); assertFalse(update.newerThan(9, 25))
    }
    @Test fun downloadUrlUsesOnlyFixedRepositoryAndValidatedNames() {
        assertEquals("https://github.com/xycvip/AppDownload/releases/download/hongguotv-v0.9.0+1/HongguoTV-0.9.0-build.1.apk", update().downloadUrl)
        for (value in listOf("../../bad.apk", "evil.apk", "https://example.com/evil.apk", "HongguoTV-1/2.apk", "hongguotv-kotlin-0.9.0-build.1-android8.apk")) {
            val o = json(); o.getJSONObject("apk").put("name", value)
            assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(o.toString()) }
        }
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(json().put("tag", "../../other").toString()) }
    }
    @Test fun rejectOtherPackageAndInvalidSchema() {
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(json().put("packageName", "other.app").toString()) }
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(json().put("schema", 2).toString()) }
    }
    @Test fun enforceVersionSizeAndChecksumBounds() {
        for (code in listOf(0L, -1L, Int.MAX_VALUE.toLong()+1)) assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(json().put("versionCode", code).toString()) }
        for (size in listOf(0L, -1L, AppUpdate.MAX_APK_BYTES+1)) {
            val o = json(); o.getJSONObject("apk").put("size", size)
            assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(o.toString()) }
        }
        val o = json(); o.getJSONObject("apk").put("sha256", "invalid")
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(o.toString()) }
    }
    @Test fun android6ManifestIsAcceptedAndGatesCompatibility() {
        // 应用最低支持已降到 Android 6（API 23），清单必须允许 23，否则自动更新在解析阶段就失败。
        val update = AppUpdate.parse(json().put("minSdk", 23).toString())
        assertEquals(23, update.minSdk)
        assertTrue(update.newerThan(9, 23))
        assertFalse(update.newerThan(9, 22))
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(json().put("minSdk", 22).toString()) }
    }

    @Test fun verifiedDownloadAtomicallyReplacesOldFile() = withFile { file ->
        file.writeText("previous"); val progress = mutableListOf<Int>()
        UpdateFiles.receive(ByteArrayInputStream(bytes), file, update(), progress::add)
        assertTrue(UpdateFiles.verify(file, update())); assertEquals(100, progress.last()); assertFalse(File(file.path+".part").exists())
    }
    @Test fun truncatedDownloadPreservesPreviousFile() = withFile { file ->
        file.writeText("previous")
        assertThrows(IOException::class.java) { UpdateFiles.receive(ByteArrayInputStream(bytes.copyOf(4)), file, update()) }
        assertEquals("previous", file.readText()); assertFalse(File(file.path+".part").exists())
    }
    @Test fun oversizedDownloadIsRejectedAndRemoved() = withFile { file ->
        assertThrows(IOException::class.java) { UpdateFiles.receive(ByteArrayInputStream(bytes+byteArrayOf(1)), file, update()) }
        assertFalse(file.exists()); assertFalse(File(file.path+".part").exists())
    }
    @Test fun checksumMismatchCannotBecomeInstallableFile() = withFile { file ->
        val corrupt = bytes.copyOf(); corrupt[0] = 0
        assertThrows(IOException::class.java) { UpdateFiles.receive(ByteArrayInputStream(corrupt), file, update()) }
        assertFalse(file.exists()); assertFalse(File(file.path+".part").exists())
    }
    @Test fun interruptedDownloadCleansUpPartialFile() = withFile { file ->
        Thread.currentThread().interrupt()
        try { assertThrows(IOException::class.java) { UpdateFiles.receive(ByteArrayInputStream(bytes), file, update()) } }
        finally { Thread.interrupted() }
        assertFalse(file.exists()); assertFalse(File(file.path+".part").exists())
    }
    @Test fun cacheMustStillMatchExpectedContent() = withFile { file ->
        file.writeBytes(bytes); assertTrue(UpdateFiles.verify(file, update()))
        file.writeBytes(ByteArray(bytes.size)); assertFalse(UpdateFiles.verify(file, update()))
    }

    @Test fun betaChannelAcceptsOnlyItsOwnPackageAndReleaseAssets() {
        val betaJson = JSONObject()
            .put("schema", 1)
            .put("packageName", AppUpdate.BETA_PACKAGE)
            .put("versionCode", 2)
            .put("versionName", "0.0.2")
            .put("minSdk", 26)
            .put("tag", "hongguotv-bate-v0.0.2")
            .put("apk", JSONObject()
                .put("name", "HongguoTV-0.0.2.apk")
                .put("size", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }))
        val beta = AppUpdate.parse(
            betaJson.toString(),
            AppUpdate.BETA_PACKAGE,
            AppUpdate.BETA_REPOSITORY,
            AppUpdate.BETA_TAG_PREFIX,
            "HongguoTV-"
        )
        assertEquals(
            "https://github.com/xycvip/HongGuoTV/releases/download/hongguotv-bate-v0.0.2/HongguoTV-0.0.2.apk",
            beta.downloadUrl
        )
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(betaJson.toString()) }

        val crossedChannel = JSONObject(betaJson.toString())
            .put("tag", "hongguotv-v0.0.2")
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(
                crossedChannel.toString(),
                AppUpdate.BETA_PACKAGE,
                AppUpdate.BETA_REPOSITORY,
                AppUpdate.BETA_TAG_PREFIX,
                "HongguoTV-"
            )
        }
    }
    @Test fun latestReleaseManifestUsesGitHubLatestAndIgnoresOtherChannels() {
        val latest = JSONObject()
            .put("tag_name", "hongguotv-bate-v0.0.10")
            .put("draft", false)
            .put("prerelease", false)
            .put("assets", org.json.JSONArray().put(JSONObject()
                .put("name", "update.json")
                .put("browser_download_url", "https://example.test/0.0.10/update.json")))
        assertEquals(
            "https://example.test/0.0.10/update.json",
            latestReleaseManifestUrl(latest, AppUpdate.BETA_TAG_PREFIX)
        )
        assertNull(latestReleaseManifestUrl(latest, AppUpdate.OFFICIAL_TAG_PREFIX))
    }

    @Test fun officialManifestAcceptsOnlyExactGitCodeReleaseAssetUrl() {
        val o = json()
        o.getJSONObject("apk").put(
            "url",
            "https://gitcode.com/xycvip/hongguotv/releases/download/hongguotv-v0.9.0+1/HongguoTV-0.9.0-build.1.apk"
        )
        assertEquals(
            "https://gitcode.com/xycvip/hongguotv/releases/download/hongguotv-v0.9.0+1/HongguoTV-0.9.0-build.1.apk",
            AppUpdate.parse(o.toString()).downloadUrl
        )
        o.getJSONObject("apk").put("url", "https://gitcode.com/other/repo/releases/download/hongguotv-v0.9.0+1/HongguoTV-0.9.0-build.1.apk")
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(o.toString()) }
    }

    @Test fun gitCodeLatestManifestUsesApiBrowserDownloadUrl() {
        val tag = "hongguotv-v1.1.31"
        val url = "https://gitcode.com/xycvip/hongguotv/releases/download/$tag/update.json"
        val release = JSONObject()
            .put("tag_name", tag)
            .put("prerelease", false)
            .put("release_status", "latest")
            .put("assets", org.json.JSONArray()
                .put(JSONObject().put("name", "HongguoTV-1.1.27.apk").put("type", "attach")
                    .put("browser_download_url", "https://gitcode.com/xycvip/hongguotv/-/releases/$tag/downloads/HongguoTV-1.1.27.apk"))
                .put(JSONObject().put("name", "update.json").put("type", "attach").put("browser_download_url", url)))
        assertEquals(url, gitCodeLatestReleaseManifestUrl(release, AppUpdate.OFFICIAL_TAG_PREFIX))
        assertNull(gitCodeLatestReleaseManifestUrl(release, AppUpdate.BETA_TAG_PREFIX))
        assertNull(gitCodeLatestReleaseManifestUrl(JSONObject(release.toString()).put("release_status", "released"), AppUpdate.OFFICIAL_TAG_PREFIX))
        assertNull(gitCodeLatestReleaseManifestUrl(JSONObject(release.toString()).put("prerelease", true), AppUpdate.OFFICIAL_TAG_PREFIX))
        val wrongAsset = JSONObject(release.toString())
        wrongAsset.put("assets", org.json.JSONArray().put(JSONObject()
            .put("name", "update.json").put("type", "source").put("browser_download_url", url)))
        assertNull(gitCodeLatestReleaseManifestUrl(wrongAsset, AppUpdate.OFFICIAL_TAG_PREFIX))
    }

    @Test fun latestReleaseManifestRejectsDraftPrereleaseAndMissingAsset() {
        val release = JSONObject()
            .put("tag_name", "hongguotv-bate-v0.0.11")
            .put("assets", org.json.JSONArray().put(JSONObject()
                .put("name", "update.json")
                .put("browser_download_url", "https://example.test/update.json")))
        assertNull(latestReleaseManifestUrl(JSONObject(release.toString()).put("draft", true), AppUpdate.BETA_TAG_PREFIX))
        assertNull(latestReleaseManifestUrl(JSONObject(release.toString()).put("prerelease", true), AppUpdate.BETA_TAG_PREFIX))
        assertNull(latestReleaseManifestUrl(
            JSONObject().put("tag_name", "hongguotv-bate-v0.0.11").put("assets", org.json.JSONArray()),
            AppUpdate.BETA_TAG_PREFIX
        ))
    }

    @Test fun manifestTagAndFileNameMustMatchVersionName() {
        // tag 后缀与 versionName 不一致：拒绝（防止复用旧 tag 发布错版本）。
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(json().put("tag", "hongguotv-v1.0.0").toString())
        }
        // APK 文件名缺少同一版本号 token：拒绝。
        val wrongName = json()
        wrongName.getJSONObject("apk").put("name", "HongguoTV-1.0.0-build.1.apk")
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(wrongName.toString())
        }
        // 完整版本号命中文件名时通过；版本号不能只是更长数字串的后缀（0.9 不匹配 10.9）。
        val extended = json().put("versionName", "0.9.1").put("tag", "hongguotv-v0.9.1")
        extended.getJSONObject("apk").put("name", "HongguoTV-0.9.1-build.1.apk")
        assertEquals("HongguoTV-0.9.1-build.1.apk", AppUpdate.parse(extended.toString()).fileName)
        val partial = json().put("versionName", "0.9").put("tag", "hongguotv-v0.9")
        partial.getJSONObject("apk").put("name", "HongguoTV-10.9-build.1.apk")
        assertThrows(IllegalArgumentException::class.java) { AppUpdate.parse(partial.toString()) }
    }

}
