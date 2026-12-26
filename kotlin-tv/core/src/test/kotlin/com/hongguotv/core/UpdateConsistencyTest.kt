package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest

/**
 * 更新安装前构建一致性：清单版本、APK 版本、已安装/运行版本、包名、minSdk、签名任一不符都必须阻断安装。
 */
class UpdateConsistencyTest {
    private val bytes = "apk-bytes".toByteArray()
    private val update: AppUpdate = AppUpdate.parse(
        JSONObject()
            .put("schema", 1)
            .put("packageName", AppUpdate.OFFICIAL_PACKAGE)
            .put("versionCode", 41)
            .put("versionName", "1.2.23")
            .put("minSdk", 23)
            .put("tag", "hongguotv-v1.2.23")
            .put(
                "apk",
                JSONObject()
                    .put("name", "HongguoTV-1.2.23.apk")
                    .put("size", bytes.size)
                    .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }),
            )
            .toString()
    )
    private val installed = ApkBuildIdentity(
        packageName = AppUpdate.OFFICIAL_PACKAGE,
        versionCode = 40,
        versionName = "1.2.22",
        minSdk = 23,
        signers = setOf("AA:BB"),
    )
    private val candidate = ApkBuildIdentity(
        packageName = AppUpdate.OFFICIAL_PACKAGE,
        versionCode = 41,
        versionName = "1.2.23",
        minSdk = 23,
        signers = setOf("AA:BB"),
    )

    private fun verify(
        installedIdentity: ApkBuildIdentity = installed,
        candidateIdentity: ApkBuildIdentity = candidate,
        runningVersionCode: Long = installed.versionCode,
        deviceSdk: Int = 34,
        expectedPackageName: String = AppUpdate.OFFICIAL_PACKAGE,
        manifest: AppUpdate = update,
    ) = UpdateConsistency.verifyInstall(
        update = manifest,
        expectedPackageName = expectedPackageName,
        installed = installedIdentity,
        candidate = candidateIdentity,
        runningVersionCode = runningVersionCode,
        deviceSdk = deviceSdk,
    )

    private fun assertRejected(fragment: String, block: () -> Unit) {
        val error = assertThrows(IOException::class.java) { block() }
        assert(error.message.orEmpty().contains(fragment)) { "期望错误包含「$fragment」，实际：${error.message}" }
    }

    @Test
    fun consistentBuildPasses() {
        verify()
    }

    @Test
    fun wrongPackageIsRejected() {
        assertRejected("包名") { verify(expectedPackageName = "other.app") }
        assertRejected("包名") { verify(candidateIdentity = candidate.copy(packageName = "other.app")) }
        assertRejected("包名") { verify(installedIdentity = installed.copy(packageName = "other.app")) }
    }

    @Test
    fun missingCandidateVersionNameIsRejected() {
        assertRejected("版本名称缺失") { verify(candidateIdentity = candidate.copy(versionName = " ")) }
    }

    @Test
    fun versionCodeMustMatchManifestAndBeHigher() {
        assertRejected("版本号与更新信息不一致") {
            verify(candidateIdentity = candidate.copy(versionCode = 42))
        }
        // 已安装版本已经等于清单版本：不是更新。
        assertRejected("不是更高版本") {
            verify(installedIdentity = installed.copy(versionCode = 41))
        }
        // 正在运行的版本更高（例如回滚场景）：同样拒绝。
        assertRejected("不是更高版本") {
            verify(runningVersionCode = 42)
        }
    }

    @Test
    fun versionNameMustMatchManifest() {
        assertRejected("版本名称与更新信息不一致") {
            verify(candidateIdentity = candidate.copy(versionName = "1.2.24"))
        }
    }

    @Test
    fun minSdkMustBeCompatibleAndConsistent() {
        assertRejected("当前设备暂不支持") { verify(deviceSdk = 22) }
        assertRejected("最低系统版本与更新信息不一致") {
            verify(candidateIdentity = candidate.copy(minSdk = 26))
        }
        // API 24 以下读不到 ApplicationInfo.minSdkVersion，null 视为交给系统安装器校验。
        verify(candidateIdentity = candidate.copy(minSdk = null))
    }

    @Test
    fun signaturesMustBePresentAndIdentical() {
        assertRejected("无法读取安装包签名") {
            verify(installedIdentity = installed.copy(signers = emptySet()))
        }
        assertRejected("无法读取安装包签名") {
            verify(candidateIdentity = candidate.copy(signers = emptySet()))
        }
        assertRejected("签名与当前应用不一致") {
            verify(candidateIdentity = candidate.copy(signers = setOf("CC:DD")))
        }
    }

    @Test
    fun manifestVersionConsistencyIsCheckedAtParseTime() {
        val base = JSONObject()
            .put("schema", 1)
            .put("packageName", AppUpdate.OFFICIAL_PACKAGE)
            .put("versionCode", 41)
            .put("versionName", "1.2.23")
            .put("minSdk", 23)
            .put("tag", "hongguotv-v1.2.23")
            .put("apk", JSONObject()
                .put("name", "HongguoTV-1.2.23.apk")
                .put("size", bytes.size)
                .put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }))

        // tag 后缀与 versionName 不一致。
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(JSONObject(base.toString()).put("tag", "hongguotv-v1.2.24").toString())
        }
        // 文件名不带同一版本号 token（不同版本号不能混淆）。
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(JSONObject(base.toString())
                .put("apk", JSONObject(base.getJSONObject("apk").toString()).put("name", "HongguoTV-1.2.24.apk"))
                .toString())
        }
        // 版本号出现在更长数字串里不算命中（1.2.2 不能匹配 1.2.23）。
        assertThrows(IllegalArgumentException::class.java) {
            AppUpdate.parse(JSONObject(base.toString())
                .put("versionName", "1.2.2")
                .put("tag", "hongguotv-v1.2.2")
                .put("apk", JSONObject(base.getJSONObject("apk").toString()).put("name", "HongguoTV-1.2.23.apk"))
                .toString())
        }
        assertEquals("HongguoTV-1.2.23.apk", AppUpdate.parse(base.toString()).fileName)
    }
}
