package com.example.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class InstallLaunchResult(
    val launched: Boolean,
    val message: String,
    val needsUnknownSourcesPermission: Boolean = false
)

/**
 * Android platform bridge for in-app update download directory & APK installation via FileProvider.
 */
object AppUpdatePlatformBridge {

    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

    fun currentPlatform(): UpdatePlatform = UpdatePlatform.ANDROID

    fun supportsRevealFolder(): Boolean = false

    fun getUpdateDownloadDir(context: Context): File {
        val appContext = context.applicationContext ?: context
        // Clean up any legacy external updates folder so untrusted external APKs are never left behind
        runCatching {
            appContext.getExternalFilesDir("updates")?.takeIf { it.exists() }?.deleteRecursively()
        }
        return File(appContext.filesDir, "updates").apply { mkdirs() }
    }

    fun installUpdateFile(
        context: Context,
        file: File,
        expectedSha256: String? = null,
        sha256Verified: Boolean = false
    ): InstallLaunchResult {
        if (!file.isFile) {
            return InstallLaunchResult(launched = false, message = "安装包文件不存在，请重新下载。")
        }

        val cleanExpectedHash = expectedSha256?.trim()
        if (!cleanExpectedHash.isNullOrEmpty()) {
            if (!SHA256_HEX_REGEX.matches(cleanExpectedHash) ||
                !computeFileSha256(file).equals(cleanExpectedHash, ignoreCase = true)
            ) {
                runCatching { file.delete() }
                return InstallLaunchResult(
                    launched = false,
                    message = "安装包 SHA-256 校验未通过（文件可能已被篡改或损坏），已删除该文件。"
                )
            }
        }

        val apkVerifyError = verifyApkPackageAndSignature(context, file)
        if (apkVerifyError != null) {
            runCatching { file.delete() }
            return InstallLaunchResult(launched = false, message = apkVerifyError)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val canInstall = runCatching { context.packageManager.canRequestPackageInstalls() }
                .getOrDefault(true)
            if (!canInstall) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return runCatching {
                    context.startActivity(permIntent)
                    InstallLaunchResult(
                        launched = false,
                        message = "请在系统设置中允许 PhonAcq 安装应用，返回后再次点击「立即安装」。",
                        needsUnknownSourcesPermission = true
                    )
                }.getOrElse {
                    InstallLaunchResult(
                        launched = false,
                        message = "请先在系统设置中开启 PhonAcq 的「安装未知应用」权限。",
                        needsUnknownSourcesPermission = true
                    )
                }
            }
        }

        return runCatching {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunchResult(
                launched = true,
                message = "已调起系统安装程序，请按提示完成更新。"
            )
        }.getOrElse { e ->
            InstallLaunchResult(
                launched = false,
                message = "无法启动系统安装程序：${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private fun verifyApkPackageAndSignature(context: Context, apkFile: File): String? {
        return runCatching {
            val pm = context.packageManager
            val expectedPkg = context.packageName
            val archiveInfo: PackageInfo?
            val installedInfo: PackageInfo?
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val flags = PackageManager.GET_SIGNING_CERTIFICATES
                archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        PackageManager.PackageInfoFlags.of(flags.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                }
                installedInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(
                        expectedPkg,
                        PackageManager.PackageInfoFlags.of(flags.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(expectedPkg, flags)
                }
            } else {
                @Suppress("DEPRECATION")
                val flags = PackageManager.GET_SIGNATURES
                @Suppress("DEPRECATION")
                archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                @Suppress("DEPRECATION")
                installedInfo = pm.getPackageInfo(expectedPkg, flags)
            }

            if (archiveInfo == null) {
                return@runCatching "无法解析安装包签名信息，已删除并拒绝安装。"
            }
            if (archiveInfo.packageName != expectedPkg) {
                return@runCatching "安装包包名不匹配（预期 $expectedPkg，实际 ${archiveInfo.packageName}），已拒绝安装。"
            }

            val archiveDigests = extractCertSha256Digests(archiveInfo)
            val installedDigests = extractCertSha256Digests(installedInfo)
            if (archiveDigests.isEmpty() || installedDigests.isEmpty()) {
                return@runCatching "无法读取安装包或当前应用的签名证书，已拒绝安装。"
            }
            if (archiveDigests != installedDigests) {
                return@runCatching "安装包签名证书与当前应用不一致，已删除并拒绝安装。"
            }
            null
        }.getOrElse {
            "安装包签名校验失败，已拒绝安装。"
        }
    }

    private fun extractCertSha256Digests(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() }
                    ?: signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.mapTo(LinkedHashSet()) { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun openDownloadFolder(context: Context, file: File): Boolean = false
}
