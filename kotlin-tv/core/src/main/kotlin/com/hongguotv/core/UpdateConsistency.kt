// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException

/** 从 APK / 已安装包提取出的构建身份，供更新安装前一致性校验。 */
data class ApkBuildIdentity(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val minSdk: Int?,
    val signers: Set<String>,
)

/**
 * 更新安装前的版本/构建一致性校验：
 * 不只核对 SHA-256，还要确认「清单版本 = 下载 APK 版本 = 更高版本」、
 * 包名一致、最低系统版本一致、签名证书与当前安装包完全一致。
 */
object UpdateConsistency {
    @Suppress("ThrowsCount")
    fun verifyInstall(
        update: AppUpdate,
        expectedPackageName: String,
        installed: ApkBuildIdentity,
        candidate: ApkBuildIdentity,
        runningVersionCode: Long,
        deviceSdk: Int,
    ) {
        if (expectedPackageName.isBlank() ||
            installed.packageName != expectedPackageName ||
            candidate.packageName != expectedPackageName ||
            candidate.packageName != installed.packageName
        ) {
            throw IOException("安装包包名与当前应用不一致，已阻止安装")
        }
        if (candidate.versionName.isNullOrBlank()) {
            throw IOException("安装包版本名称缺失，已阻止安装")
        }
        val minimumInstalled = maxOf(installed.versionCode, runningVersionCode)
        if (candidate.versionCode != update.versionCode) {
            throw IOException("安装包版本号与更新信息不一致，已阻止安装")
        }
        if (update.versionCode <= minimumInstalled) {
            throw IOException("更新版本不是更高版本，已阻止安装")
        }
        if (candidate.versionName != update.versionName) {
            throw IOException("安装包版本名称与更新信息不一致，已阻止安装")
        }
        if (update.minSdk > deviceSdk) {
            throw IOException("此更新需要 Android API ${update.minSdk}，当前设备暂不支持")
        }
        // ApplicationInfo.minSdkVersion 是 API 24 才有；低版本系统安装器会自行校验。
        if (candidate.minSdk != null && candidate.minSdk != update.minSdk) {
            throw IOException("安装包最低系统版本与更新信息不一致，已阻止安装")
        }
        if (installed.signers.isEmpty() || candidate.signers.isEmpty()) {
            throw IOException("无法读取安装包签名，已阻止安装")
        }
        if (candidate.signers != installed.signers) {
            throw IOException("安装包签名与当前应用不一致，已阻止安装")
        }
    }
}
