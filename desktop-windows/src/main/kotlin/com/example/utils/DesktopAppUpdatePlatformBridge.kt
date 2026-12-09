@file:Suppress("PackageDirectoryMismatch")

package com.example.utils

import android.content.Context
import java.awt.Desktop
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.system.exitProcess

data class InstallLaunchResult(
    val launched: Boolean,
    val message: String,
    val needsUnknownSourcesPermission: Boolean = false
)

/**
 * Desktop JVM (Windows / macOS) platform bridge for in-app update download storage,
 * installer launch (`.exe` / `.msi` / `.dmg`), and system file explorer reveal.
 */
object AppUpdatePlatformBridge {

    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

    @Volatile
    private var preExitCleanupHook: (() -> Unit)? = null

    fun registerPreExitCleanup(cleanup: (() -> Unit)?) {
        preExitCleanupHook = cleanup
    }

    fun currentPlatform(): UpdatePlatform {
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val osArch = System.getProperty("os.arch", "").lowercase(Locale.ROOT)
        return when {
            osName.contains("win") -> UpdatePlatform.WINDOWS_X64
            osName.contains("mac") || osName.contains("darwin") -> {
                if (osArch.contains("aarch64") || osArch.contains("arm64")) {
                    UpdatePlatform.MACOS_ARM64
                } else {
                    UpdatePlatform.MACOS_X64
                }
            }
            else -> UpdatePlatform.UNSUPPORTED
        }
    }

    fun supportsRevealFolder(): Boolean = true

    fun getUpdateDownloadDir(context: Context): File {
        val appContext = context.applicationContext ?: context
        val updatesDir = File(appContext.filesDir, "updates").apply { mkdirs() }
        runCatching {
            updatesDir.setReadable(false, false)
            updatesDir.setWritable(false, false)
            updatesDir.setExecutable(false, false)
            updatesDir.setReadable(true, true)
            updatesDir.setWritable(true, true)
            updatesDir.setExecutable(true, true)
        }
        return updatesDir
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
        val cleanExpected = expectedSha256?.trim().orEmpty()
        if (!sha256Verified || !SHA256_HEX_REGEX.matches(cleanExpected)) {
            return InstallLaunchResult(
                launched = false,
                message = "缺少已验证的 SHA-256 校验摘要，出于安全策略已禁止启动未校验安装程序，请前往发布页手动下载。"
            )
        }
        val privateUpdatesDir = runCatching { getUpdateDownloadDir(context).canonicalFile }.getOrNull()
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull()
        if (privateUpdatesDir == null || canonicalFile == null || canonicalFile.parentFile != privateUpdatesDir) {
            return InstallLaunchResult(
                launched = false,
                message = "安装包不在受信任的应用私有更新目录中，已拒绝启动。"
            )
        }
        val actualHash = runCatching { computeFileSha256(canonicalFile) }.getOrNull()
        if (actualHash == null || !actualHash.equals(cleanExpected, ignoreCase = true)) {
            runCatching { canonicalFile.delete() }
            return InstallLaunchResult(
                launched = false,
                message = "安装包 SHA-256 校验失败（文件可能已被修改或损坏），已删除该文件。"
            )
        }

        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        val ext = canonicalFile.extension.lowercase(Locale.ROOT)

        return runCatching {
            when {
                osName.contains("win") -> {
                    if (ext == "msi") {
                        ProcessBuilder("msiexec", "/i", canonicalFile.absolutePath).start()
                    } else {
                        ProcessBuilder(canonicalFile.absolutePath).start()
                    }
                    // Orderly stop recording, clear ViewModel, flush prefs, and close SQLite before exitProcess(0)
                    thread(isDaemon = true, name = "phonacq-update-exit") {
                        runCatching { preExitCleanupHook?.invoke() }
                        runCatching { Thread.sleep(900L) }
                        exitProcess(0)
                    }
                    InstallLaunchResult(
                        launched = true,
                        message = "已启动安装程序，PhonAcq 将自动关闭以完成覆盖更新。"
                    )
                }
                osName.contains("mac") || osName.contains("darwin") -> {
                    ProcessBuilder("open", canonicalFile.absolutePath).start()
                    InstallLaunchResult(
                        launched = true,
                        message = "已打开 DMG 安装镜像，请将 PhonAcq 拖入「应用程序」覆盖原版本。"
                    )
                }
                else -> {
                    if (Desktop.isDesktopSupported()) {
                        Desktop.getDesktop().open(canonicalFile)
                    }
                    InstallLaunchResult(
                        launched = true,
                        message = "已打开安装包：${canonicalFile.name}"
                    )
                }
            }
        }.getOrElse { e ->
            InstallLaunchResult(
                launched = false,
                message = "无法启动安装包：${e.message ?: e.javaClass.simpleName}"
            )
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

    fun openDownloadFolder(context: Context, file: File): Boolean {
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        return runCatching {
            when {
                osName.contains("win") -> {
                    if (file.exists()) {
                        ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
                    } else {
                        ProcessBuilder("explorer.exe", file.parentFile?.absolutePath ?: return false).start()
                    }
                    true
                }
                osName.contains("mac") || osName.contains("darwin") -> {
                    if (file.exists()) {
                        ProcessBuilder("open", "-R", file.absolutePath).start()
                    } else {
                        ProcessBuilder("open", file.parentFile?.absolutePath ?: return false).start()
                    }
                    true
                }
                else -> {
                    val parent = file.parentFile ?: return false
                    if (Desktop.isDesktopSupported()) {
                        Desktop.getDesktop().open(parent)
                        true
                    } else {
                        false
                    }
                }
            }
        }.getOrDefault(false)
    }
}
