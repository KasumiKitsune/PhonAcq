package com.example.ui.filepicker

import java.awt.FileDialog
import java.awt.Frame
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilenameFilter
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.filechooser.FileNameExtensionFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

enum class DesktopFilePickerMode {
    OPEN_SINGLE,
    OPEN_MULTIPLE,
    OPEN_DIRECTORY,
    SAVE_FILE
}

data class FileFilterCategory(
    val id: String,
    val label: String,
    val extensions: List<String> // lowercase without leading dot; empty = *.*
) {
    fun matches(file: File): Boolean {
        if (file.isDirectory) return true
        if (extensions.isEmpty()) return true
        val lowerName = file.name.lowercase()
        return extensions.any { ext -> lowerName.endsWith(".${ext.lowercase()}") }
    }
}

/**
 * Invokes the newest modern native OS file dialog across Windows 10/11, macOS, Linux, and Wine:
 * - Windows 10/11: Modern Common Item Dialog (`IFileOpenDialog` / `IFileSaveDialog`) via STA
 *   `.NET OpenFileDialog / SaveFileDialog` (`AutoUpgradeEnabled = $true`) with real categorized
 *   file-type dropdowns, UTF-8/UTF-16LE clean encoding, and `ComposeWindow` HWND ownership.
 * - Wine on Linux: Automatically bridges to Linux XDG Portal / GTK4 `zenity` when available so
 *   users never see Wine's archaic 1998 `comdlg32` dialog.
 * - macOS: Native Cocoa `NSOpenPanel` / `NSSavePanel` via `osascript` with `of type` filters.
 * - Linux: Modern XDG Desktop Portal / GTK `zenity` or KDE `kdialog` with categorized filters.
 */
object ModernNativeFileDialogs {

    suspend fun showNativeFileDialog(
        ownerFrame: Frame?,
        windowHandle: Long?,
        mode: DesktopFilePickerMode,
        title: String,
        initialDirectory: File,
        suggestedFileName: String,
        filters: List<FileFilterCategory>,
        activeFilterIndex: Int,
        maxSelectionCount: Int = 100
    ): List<File> = withContext(Dispatchers.IO) {
        val osName = System.getProperty("os.name", "").lowercase()
        val startDir = initialDirectory.takeIf { it.exists() && it.isDirectory }
            ?: initialDirectory.parentFile?.takeIf { it.exists() && it.isDirectory }
            ?: File(System.getProperty("user.home", "."))

        val orderedFilters = reorderFiltersWithActiveFirst(filters, activeFilterIndex)

        when {
            osName.contains("win") -> {
                if (isRunningUnderWine()) {
                    showWineLinuxBridgeDialog(mode, title, startDir, suggestedFileName, orderedFilters)
                        ?.let { return@withContext it.take(maxSelectionCount.coerceAtLeast(1)) }
                }
                showWindowsModernCommonItemDialog(
                    windowHandle = windowHandle,
                    mode = mode,
                    title = title,
                    startDir = startDir,
                    suggestedFileName = suggestedFileName,
                    filters = orderedFilters
                )?.let { return@withContext it.take(maxSelectionCount.coerceAtLeast(1)) }
            }

            osName.contains("mac") || osName.contains("darwin") -> {
                showMacCocoaPanel(
                    mode = mode,
                    title = title,
                    startDir = startDir,
                    suggestedFileName = suggestedFileName,
                    activeFilter = orderedFilters.firstOrNull()
                )?.let { return@withContext it.take(maxSelectionCount.coerceAtLeast(1)) }
            }

            else -> {
                showLinuxPortalDialog(
                    mode = mode,
                    title = title,
                    startDir = startDir,
                    suggestedFileName = suggestedFileName,
                    filters = orderedFilters
                )?.let { return@withContext it.take(maxSelectionCount.coerceAtLeast(1)) }
            }
        }

        // Clean parented system-LAF fallback (owned by PhonAcq's ComposeWindow with custom icon)
        showParentedFallbackDialog(
            ownerFrame = ownerFrame,
            mode = mode,
            title = title,
            startDir = startDir,
            suggestedFileName = suggestedFileName,
            filters = orderedFilters,
            maxSelectionCount = maxSelectionCount
        )
    }

    private fun reorderFiltersWithActiveFirst(
        filters: List<FileFilterCategory>,
        activeIndex: Int
    ): List<FileFilterCategory> {
        if (filters.isEmpty()) {
            return listOf(FileFilterCategory("all", "所有文件 (*.*)", emptyList()))
        }
        val validIdx = activeIndex.coerceIn(0, filters.lastIndex)
        if (validIdx == 0) return filters
        val picked = filters[validIdx]
        return listOf(picked) + filters.filterIndexed { idx, _ -> idx != validIdx }
    }

    private fun isRunningUnderWine(): Boolean {
        return !System.getenv("WINEPREFIX").isNullOrBlank() ||
            !System.getenv("WINELOADERNOEXEC").isNullOrBlank() ||
            File("Z:\\usr\\bin\\zenity").exists() ||
            File("Z:\\usr\\bin\\kdialog").exists()
    }

    private val WINDOWS_COMMON_ITEM_DIALOG_ENCODED_CMD: String by lazy {
        val psScript = """
            |${'$'}ErrorActionPreference = 'Stop'
            |[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
            |Add-Type -AssemblyName System.Windows.Forms
            |[System.Windows.Forms.Application]::EnableVisualStyles()
            |${'$'}hwndVal = [Int64]0
            |if (-not [string]::IsNullOrWhiteSpace(${'$'}env:PHONACQ_HWND)) {
            |    [void][Int64]::TryParse(${'$'}env:PHONACQ_HWND, [ref]${'$'}hwndVal)
            |}
            |${'$'}owner = ${'$'}null
            |if (${'$'}hwndVal -ne 0) {
            |    Add-Type -TypeDefinition @"
            |using System;
            |using System.Windows.Forms;
            |public class PhonAcqWinOwner : IWin32Window {
            |    private IntPtr _h;
            |    public PhonAcqWinOwner(long h) { _h = new IntPtr(h); }
            |    public IntPtr Handle { get { return _h; } }
            |}
            |"@ -ReferencedAssemblies System.Windows.Forms
            |    ${'$'}owner = New-Object PhonAcqWinOwner(${'$'}hwndVal)
            |}
            |${'$'}mode = ${'$'}env:PHONACQ_MODE
            |if (${'$'}mode -eq 'OPEN_DIRECTORY') {
            |    ${'$'}dlg = New-Object System.Windows.Forms.FolderBrowserDialog
            |    ${'$'}dlg.Description = [string]${'$'}env:PHONACQ_TITLE
            |    ${'$'}dlg.SelectedPath = [string]${'$'}env:PHONACQ_START_DIR
            |    ${'$'}dlg.ShowNewFolderButton = ${'$'}false
            |    if (${'$'}null -ne ${'$'}owner) {
            |        ${'$'}res = ${'$'}dlg.ShowDialog(${'$'}owner)
            |    } else {
            |        ${'$'}res = ${'$'}dlg.ShowDialog()
            |    }
            |    if (${'$'}res -eq [System.Windows.Forms.DialogResult]::OK) {
            |        [Console]::Out.WriteLine('PATH:' + ${'$'}dlg.SelectedPath)
            |    } else {
            |        [Console]::Out.WriteLine('CANCELLED')
            |    }
            |} else {
            |    if (${'$'}mode -eq 'SAVE_FILE') {
            |        ${'$'}dlg = New-Object System.Windows.Forms.SaveFileDialog
            |        ${'$'}dlg.OverwritePrompt = ${'$'}true
            |        ${'$'}dlg.AddExtension = ${'$'}true
            |        if (-not [string]::IsNullOrEmpty(${'$'}env:PHONACQ_DEFAULT_EXT)) {
            |            ${'$'}dlg.DefaultExt = ${'$'}env:PHONACQ_DEFAULT_EXT
            |        }
            |        if (-not [string]::IsNullOrWhiteSpace(${'$'}env:PHONACQ_SUGGESTED_NAME)) {
            |            ${'$'}dlg.FileName = ${'$'}env:PHONACQ_SUGGESTED_NAME
            |        }
            |    } else {
            |        ${'$'}dlg = New-Object System.Windows.Forms.OpenFileDialog
            |        ${'$'}dlg.CheckFileExists = ${'$'}true
            |        ${'$'}dlg.Multiselect = (${'$'}mode -eq 'OPEN_MULTIPLE')
            |    }
            |    ${'$'}dlg.AutoUpgradeEnabled = ${'$'}true
            |    ${'$'}dlg.RestoreDirectory = ${'$'}true
            |    ${'$'}dlg.Title = [string]${'$'}env:PHONACQ_TITLE
            |    ${'$'}dlg.InitialDirectory = [string]${'$'}env:PHONACQ_START_DIR
            |    ${'$'}dlg.Filter = [string]${'$'}env:PHONACQ_FILTER
            |    if (${'$'}null -ne ${'$'}owner) {
            |        ${'$'}res = ${'$'}dlg.ShowDialog(${'$'}owner)
            |    } else {
            |        ${'$'}res = ${'$'}dlg.ShowDialog()
            |    }
            |    if (${'$'}res -eq [System.Windows.Forms.DialogResult]::OK) {
            |        if (${'$'}mode -eq 'OPEN_MULTIPLE') {
            |            foreach (${'$'}f in ${'$'}dlg.FileNames) { [Console]::Out.WriteLine('PATH:' + ${'$'}f) }
            |        } else {
            |            [Console]::Out.WriteLine('PATH:' + ${'$'}dlg.FileName)
            |        }
            |    } else {
            |        [Console]::Out.WriteLine('CANCELLED')
            |    }
            |}
        """.trimMargin()
        Base64.getEncoder().encodeToString(psScript.toByteArray(StandardCharsets.UTF_16LE))
    }

    private const val DIALOG_PROCESS_TIMEOUT_MS = 10 * 60 * 1000L
    private const val HELPER_PROCESS_TIMEOUT_MS = 5_000L
    private const val MAX_DIALOG_STDOUT_BYTES = 1024 * 1024
    private const val MAX_DIALOG_STDERR_BYTES = 64 * 1024

    private data class ProcessCaptureResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean
    )

    private fun startBoundedStreamReader(
        stream: InputStream,
        maxBytes: Int,
        threadName: String
    ): Pair<Thread, ByteArrayOutputStream> {
        val buffer = ByteArrayOutputStream(minOf(4096, maxBytes.coerceAtLeast(256)))
        val thread = Thread({
            try {
                val chunk = ByteArray(4096)
                var captured = 0
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    if (n > 0 && captured < maxBytes) {
                        val toWrite = minOf(n, maxBytes - captured)
                        synchronized(buffer) {
                            buffer.write(chunk, 0, toWrite)
                        }
                        captured += toWrite
                    }
                }
            } catch (_: Exception) {
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
        return thread to buffer
    }

    private suspend fun runProcessBounded(
        pb: ProcessBuilder,
        timeoutMs: Long,
        maxStdoutBytes: Int = MAX_DIALOG_STDOUT_BYTES,
        maxStderrBytes: Int = MAX_DIALOG_STDERR_BYTES,
        name: String
    ): ProcessCaptureResult? = runInterruptible(Dispatchers.IO) {
        var proc: Process? = null
        var outThread: Thread? = null
        var errThread: Thread? = null
        try {
            val started = pb.start()
            proc = started
            runCatching { started.outputStream.close() }
            val (ot, outBuf) = startBoundedStreamReader(started.inputStream, maxStdoutBytes, "$name-stdout")
            val (et, errBuf) = startBoundedStreamReader(started.errorStream, maxStderrBytes, "$name-stderr")
            outThread = ot
            errThread = et

            val finished = started.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                started.destroyForcibly()
                runCatching { started.waitFor(500L, TimeUnit.MILLISECONDS) }
                runCatching { started.inputStream.close() }
                runCatching { started.errorStream.close() }
                runCatching { ot.join(300L) }
                runCatching { et.join(300L) }
                val outStr = synchronized(outBuf) { outBuf.toString(StandardCharsets.UTF_8) }
                val errStr = synchronized(errBuf) { errBuf.toString(StandardCharsets.UTF_8) }
                return@runInterruptible ProcessCaptureResult(-1, outStr, errStr, timedOut = true)
            }

            runCatching { ot.join(1000L) }
            runCatching { et.join(1000L) }
            val outStr = synchronized(outBuf) { outBuf.toString(StandardCharsets.UTF_8) }
            val errStr = synchronized(errBuf) { errBuf.toString(StandardCharsets.UTF_8) }
            ProcessCaptureResult(started.exitValue(), outStr, errStr, timedOut = false)
        } catch (ie: InterruptedException) {
            proc?.destroyForcibly()
            Thread.currentThread().interrupt()
            throw ie
        } catch (ce: CancellationException) {
            proc?.destroyForcibly()
            throw ce
        } catch (_: Exception) {
            proc?.destroyForcibly()
            null
        } finally {
            runCatching { proc?.inputStream?.close() }
            runCatching { proc?.errorStream?.close() }
            runCatching { outThread?.join(300L) }
            runCatching { errThread?.join(300L) }
        }
    }

    /**
     * Launches Windows 10/11 modern `IFileOpenDialog` / `IFileSaveDialog` via hidden STA PowerShell.
     * Uses a completely static UTF-16LE `-EncodedCommand` script and passes all dynamic paths, titles,
     * suggested file names, and filter strings strictly through `PHONACQ_*` environment variables so
     * ASCII/Unicode quotes or metacharacters can never inject commands or break parsing.
     */
    private suspend fun showWindowsModernCommonItemDialog(
        windowHandle: Long?,
        mode: DesktopFilePickerMode,
        title: String,
        startDir: File,
        suggestedFileName: String,
        filters: List<FileFilterCategory>
    ): List<File>? {
        return try {
            val winFilterSpec = buildWindowsFilterSpec(filters)
            val defaultExt = suggestedFileName.substringAfterLast('.', "").lowercase()
            val hwndValue = windowHandle ?: 0L

            val pb = ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-WindowStyle",
                "Hidden",
                "-Sta",
                "-EncodedCommand",
                WINDOWS_COMMON_ITEM_DIALOG_ENCODED_CMD
            )
            val env = pb.environment()
            env["PHONACQ_MODE"] = mode.name
            env["PHONACQ_HWND"] = hwndValue.toString()
            env["PHONACQ_TITLE"] = title
            env["PHONACQ_START_DIR"] = startDir.absolutePath
            env["PHONACQ_FILTER"] = winFilterSpec
            if (suggestedFileName.isNotBlank()) {
                env["PHONACQ_SUGGESTED_NAME"] = suggestedFileName
            } else {
                env.remove("PHONACQ_SUGGESTED_NAME")
            }
            if (defaultExt.isNotEmpty()) {
                env["PHONACQ_DEFAULT_EXT"] = defaultExt
            } else {
                env.remove("PHONACQ_DEFAULT_EXT")
            }

            val res = runProcessBounded(pb, DIALOG_PROCESS_TIMEOUT_MS, name = "PhonAcq-WinFileDlg") ?: return null
            if (res.timedOut || res.exitCode != 0) return null

            val outputLines = res.stdout.lines()
            if (outputLines.any { it.trim() == "CANCELLED" }) {
                return emptyList()
            }
            val selected = outputLines
                .filter { it.startsWith("PATH:") }
                .map { File(it.removePrefix("PATH:").trim()) }
                .filter { it.path.isNotBlank() }
            if (selected.isNotEmpty()) selected else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun buildWindowsFilterSpec(filters: List<FileFilterCategory>): String {
        val entries = mutableListOf<String>()
        for (cat in filters) {
            if (cat.extensions.isEmpty()) {
                entries.add("${cat.label.replace('|', ' ')}|*.*")
            } else {
                val pattern = cat.extensions.joinToString(";") { "*.${it.lowercase()}" }
                val cleanLabel = cat.label.replace('|', ' ')
                entries.add("$cleanLabel|$pattern")
            }
        }
        if (filters.none { it.extensions.isEmpty() }) {
            entries.add("所有文件 (*.*)|*.*")
        }
        return entries.joinToString("|")
    }

    /**
     * When running Windows `.exe` under Wine on Linux, bridges to host `zenity` (GTK4 / XDG Portal)
     * via `Z:\usr\bin\zenity` so Wine users get a modern Linux file dialog instead of Wine's 1998 dialog.
     */
    private suspend fun showWineLinuxBridgeDialog(
        mode: DesktopFilePickerMode,
        title: String,
        startDir: File,
        suggestedFileName: String,
        filters: List<FileFilterCategory>
    ): List<File>? {
        val zenityWin = File("Z:\\usr\\bin\\zenity")
        if (!zenityWin.exists()) return null
        return try {
            val unixDir = winePathToUnix(startDir.absolutePath) ?: return null
            val targetPath = if (mode == DesktopFilePickerMode.SAVE_FILE && suggestedFileName.isNotBlank()) {
                "${unixDir.trimEnd('/')}/$suggestedFileName"
            } else {
                "${unixDir.trimEnd('/')}/"
            }
            val args = buildZenityCommand(
                zenityExecutable = zenityWin.absolutePath,
                mode = mode,
                title = title,
                filenameArg = targetPath,
                filters = filters
            )
            val res = runProcessBounded(ProcessBuilder(args), DIALOG_PROCESS_TIMEOUT_MS, name = "PhonAcq-WineZenity")
                ?: return null
            if (res.timedOut) return null
            if (res.exitCode != 0) return emptyList()
            val stdout = res.stdout.trim()
            if (stdout.isBlank()) return emptyList()
            stdout.split('\n', '|')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { unixPathToWineFile(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun winePathToUnix(winPath: String): String? {
        if (winPath.startsWith("Z:\\", ignoreCase = true) || winPath.startsWith("Z:/", ignoreCase = true)) {
            return "/" + winPath.substring(3).replace('\\', '/')
        }
        return try {
            val res = runProcessBounded(
                ProcessBuilder("winepath", "-u", winPath),
                HELPER_PROCESS_TIMEOUT_MS,
                maxStdoutBytes = 32 * 1024,
                name = "PhonAcq-WinePathU"
            ) ?: return null
            val out = res.stdout.trim()
            if (!res.timedOut && res.exitCode == 0 && out.isNotEmpty()) out else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun unixPathToWineFile(unixPath: String): File? {
        return try {
            val res = runProcessBounded(
                ProcessBuilder("winepath", "-w", unixPath),
                HELPER_PROCESS_TIMEOUT_MS,
                maxStdoutBytes = 32 * 1024,
                name = "PhonAcq-WinePathW"
            )
            val out = res?.stdout?.trim().orEmpty()
            if (res != null && !res.timedOut && res.exitCode == 0 && out.isNotEmpty()) {
                File(out)
            } else {
                File("Z:" + unixPath.replace('/', '\\'))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            File("Z:" + unixPath.replace('/', '\\'))
        }
    }

    /**
     * Launches native macOS Cocoa `NSOpenPanel` / `NSSavePanel` via `osascript` with safe `argv` passing.
     */
    private suspend fun showMacCocoaPanel(
        mode: DesktopFilePickerMode,
        title: String,
        startDir: File,
        suggestedFileName: String,
        activeFilter: FileFilterCategory?
    ): List<File>? {
        val osascriptBin = File("/usr/bin/osascript")
        if (!osascriptBin.exists()) return null
        return try {
            val exts = activeFilter?.extensions.orEmpty()
            val script = when (mode) {
                DesktopFilePickerMode.SAVE_FILE -> """
                    on run argv
                        set promptText to item 1 of argv
                        set startFolder to POSIX file (item 2 of argv) as alias
                        set defaultName to item 3 of argv
                        try
                            set chosenFile to choose file name with prompt promptText default location startFolder default name defaultName
                            return POSIX path of chosenFile
                        on error number -128
                            return "__CANCELLED__"
                        end try
                    end run
                """.trimIndent()

                DesktopFilePickerMode.OPEN_MULTIPLE -> """
                    on run argv
                        set promptText to item 1 of argv
                        set startFolder to POSIX file (item 2 of argv) as alias
                        set extCsv to item 3 of argv
                        try
                            if extCsv is "" then
                                set chosenList to choose file with prompt promptText default location startFolder with multiple selections allowed
                            else
                                set AppleScript's text item delimiters to ","
                                set typeList to text items of extCsv
                                set chosenList to choose file with prompt promptText default location startFolder of type typeList with multiple selections allowed
                            end if
                            set outLines to ""
                            repeat with f in chosenList
                                set outLines to outLines & (POSIX path of f) & linefeed
                            end repeat
                            return outLines
                        on error number -128
                            return "__CANCELLED__"
                        end try
                    end run
                """.trimIndent()

                DesktopFilePickerMode.OPEN_DIRECTORY -> """
                    on run argv
                        set promptText to item 1 of argv
                        set startFolder to POSIX file (item 2 of argv) as alias
                        try
                            set chosenFolder to choose folder with prompt promptText default location startFolder
                            return POSIX path of chosenFolder
                        on error number -128
                            return "__CANCELLED__"
                        end try
                    end run
                """.trimIndent()

                DesktopFilePickerMode.OPEN_SINGLE -> """
                    on run argv
                        set promptText to item 1 of argv
                        set startFolder to POSIX file (item 2 of argv) as alias
                        set extCsv to item 3 of argv
                        try
                            if extCsv is "" then
                                set chosenFile to choose file with prompt promptText default location startFolder
                            else
                                set AppleScript's text item delimiters to ","
                                set typeList to text items of extCsv
                                set chosenFile to choose file with prompt promptText default location startFolder of type typeList
                            end if
                            return POSIX path of chosenFile
                        on error number -128
                            return "__CANCELLED__"
                        end try
                    end run
                """.trimIndent()
            }

            val thirdArg = if (mode == DesktopFilePickerMode.SAVE_FILE) {
                suggestedFileName.ifBlank { "phonacq_export.zip" }
            } else {
                exts.joinToString(",")
            }

            val pb = ProcessBuilder(
                osascriptBin.absolutePath,
                "-e",
                script,
                title,
                startDir.absolutePath,
                thirdArg
            )
            val res = runProcessBounded(pb, DIALOG_PROCESS_TIMEOUT_MS, name = "PhonAcq-MacCocoaDlg") ?: return null
            if (res.timedOut || res.exitCode != 0) return null
            val stdout = res.stdout.trim()
            if (stdout == "__CANCELLED__" || stdout.isBlank()) return emptyList()
            stdout.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { File(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Launches modern Linux XDG Desktop Portal / GTK (`zenity`) or KDE Plasma (`kdialog`) dialogs.
     */
    private suspend fun showLinuxPortalDialog(
        mode: DesktopFilePickerMode,
        title: String,
        startDir: File,
        suggestedFileName: String,
        filters: List<FileFilterCategory>
    ): List<File>? {
        val zenityPaths = listOf("/usr/bin/zenity", "/bin/zenity", "/usr/local/bin/zenity")
        val zenityBin = zenityPaths.firstOrNull { File(it).canExecute() }
        if (zenityBin != null) {
            try {
                val targetPath = if (mode == DesktopFilePickerMode.SAVE_FILE && suggestedFileName.isNotBlank()) {
                    File(startDir, suggestedFileName).absolutePath
                } else {
                    startDir.absolutePath.trimEnd(File.separatorChar) + File.separator
                }
                val cmd = buildZenityCommand(zenityBin, mode, title, targetPath, filters)
                val res = runProcessBounded(ProcessBuilder(cmd), DIALOG_PROCESS_TIMEOUT_MS, name = "PhonAcq-Zenity")
                if (res != null && !res.timedOut) {
                    if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                        return res.stdout.split('\n')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { File(it) }
                    } else if (res.exitCode == 1) {
                        return emptyList()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Fall through to kdialog or Swing system LAF
            }
        }

        val kdialogBin = listOf("/usr/bin/kdialog", "/bin/kdialog").firstOrNull { File(it).canExecute() }
        if (kdialogBin != null) {
            try {
                val cmd = mutableListOf(kdialogBin, "--title", title)
                val activeCat = filters.firstOrNull()
                val kFilter = if (activeCat != null && activeCat.extensions.isNotEmpty()) {
                    "${activeCat.label} (${activeCat.extensions.joinToString(" ") { "*.$it" }})"
                } else {
                    "*.*"
                }
                when (mode) {
                    DesktopFilePickerMode.SAVE_FILE -> {
                        cmd += listOf("--getsavefilename", File(startDir, suggestedFileName).absolutePath, kFilter)
                    }
                    DesktopFilePickerMode.OPEN_MULTIPLE -> {
                        cmd += listOf("--getopenfilename", startDir.absolutePath, kFilter, "--multiple", "--separate-output")
                    }
                    DesktopFilePickerMode.OPEN_DIRECTORY -> {
                        cmd += listOf("--getexistingdirectory", startDir.absolutePath)
                    }
                    DesktopFilePickerMode.OPEN_SINGLE -> {
                        cmd += listOf("--getopenfilename", startDir.absolutePath, kFilter)
                    }
                }
                val res = runProcessBounded(ProcessBuilder(cmd), DIALOG_PROCESS_TIMEOUT_MS, name = "PhonAcq-KDialog")
                if (res != null && !res.timedOut) {
                    if (res.exitCode == 0 && res.stdout.isNotBlank()) {
                        return res.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { File(it) }
                    } else if (res.exitCode == 1) {
                        return emptyList()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
        }

        return null
    }

    private fun buildZenityCommand(
        zenityExecutable: String,
        mode: DesktopFilePickerMode,
        title: String,
        filenameArg: String,
        filters: List<FileFilterCategory>
    ): List<String> {
        val cmd = mutableListOf(
            zenityExecutable,
            "--file-selection",
            "--modal",
            "--title=$title",
            "--filename=$filenameArg"
        )
        when (mode) {
            DesktopFilePickerMode.SAVE_FILE -> {
                cmd += "--save"
                cmd += "--confirm-overwrite"
            }
            DesktopFilePickerMode.OPEN_MULTIPLE -> {
                cmd += "--multiple"
                cmd += "--separator=\n"
            }
            DesktopFilePickerMode.OPEN_DIRECTORY -> {
                cmd += "--directory"
            }
            DesktopFilePickerMode.OPEN_SINGLE -> Unit
        }
        if (mode != DesktopFilePickerMode.OPEN_DIRECTORY) {
            for (cat in filters) {
                if (cat.extensions.isEmpty()) {
                    cmd += "--file-filter=${cat.label} | *"
                } else {
                    val patterns = cat.extensions.flatMap { ext ->
                        listOf("*.${ext.lowercase()}", "*.${ext.uppercase()}")
                    }.distinct().joinToString(" ")
                    cmd += "--file-filter=${cat.label} | $patterns"
                }
            }
            if (filters.none { it.extensions.isEmpty() }) {
                cmd += "--file-filter=所有文件 (*.*) | *"
            }
        }
        return cmd
    }

    private suspend fun showParentedFallbackDialog(
        ownerFrame: Frame?,
        mode: DesktopFilePickerMode,
        title: String,
        startDir: File,
        suggestedFileName: String,
        filters: List<FileFilterCategory>,
        maxSelectionCount: Int
    ): List<File> {
        val result = ArrayList<File>()
        val showOnEdt = {
            try {
                val systemLaf = UIManager.getSystemLookAndFeelClassName()
                if (UIManager.getLookAndFeel()?.javaClass?.name != systemLaf) {
                    UIManager.setLookAndFeel(systemLaf)
                }
            } catch (_: Exception) {
            }

            val osName = System.getProperty("os.name", "").lowercase()
            if ((osName.contains("mac") || osName.contains("darwin")) && mode != DesktopFilePickerMode.OPEN_DIRECTORY) {
                val dialogMode = if (mode == DesktopFilePickerMode.SAVE_FILE) FileDialog.SAVE else FileDialog.LOAD
                val dialog = FileDialog(ownerFrame, title, dialogMode)
                try {
                    dialog.directory = startDir.absolutePath
                    if (mode == DesktopFilePickerMode.SAVE_FILE && suggestedFileName.isNotBlank()) {
                        dialog.file = suggestedFileName
                    }
                    dialog.isMultipleMode = (mode == DesktopFilePickerMode.OPEN_MULTIPLE)
                    val activeCat = filters.firstOrNull()
                    if (activeCat != null && activeCat.extensions.isNotEmpty()) {
                        dialog.filenameFilter = FilenameFilter { _, name ->
                            val lower = name.lowercase()
                            activeCat.extensions.any { lower.endsWith(".$it") }
                        }
                    }
                    dialog.isVisible = true
                    if (mode == DesktopFilePickerMode.OPEN_MULTIPLE) {
                        result.addAll(dialog.files?.toList().orEmpty().take(maxSelectionCount))
                    } else if (dialog.directory != null && dialog.file != null) {
                        result.add(File(dialog.directory, dialog.file))
                    }
                } finally {
                    runCatching { dialog.dispose() }
                }
            } else {
                val chooser = JFileChooser(startDir).apply {
                    dialogTitle = title
                    if (mode == DesktopFilePickerMode.OPEN_DIRECTORY) {
                        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                        isAcceptAllFileFilterUsed = false
                    } else {
                        isAcceptAllFileFilterUsed = true
                        isMultiSelectionEnabled = (mode == DesktopFilePickerMode.OPEN_MULTIPLE)
                        var firstExtFilter: FileNameExtensionFilter? = null
                        for (cat in filters) {
                            if (cat.extensions.isNotEmpty()) {
                                val f = FileNameExtensionFilter(cat.label, *cat.extensions.toTypedArray())
                                addChoosableFileFilter(f)
                                if (firstExtFilter == null) firstExtFilter = f
                            }
                        }
                        if (firstExtFilter != null) {
                            fileFilter = firstExtFilter
                        }
                        if (mode == DesktopFilePickerMode.SAVE_FILE && suggestedFileName.isNotBlank()) {
                            selectedFile = File(startDir, suggestedFileName)
                        }
                    }
                }
                val status = if (mode == DesktopFilePickerMode.SAVE_FILE) {
                    chooser.showSaveDialog(ownerFrame)
                } else {
                    chooser.showOpenDialog(ownerFrame)
                }
                if (status == JFileChooser.APPROVE_OPTION) {
                    if (mode == DesktopFilePickerMode.OPEN_MULTIPLE) {
                        result.addAll(chooser.selectedFiles?.toList().orEmpty().take(maxSelectionCount))
                    } else {
                        chooser.selectedFile?.let { result.add(it) }
                    }
                }
            }
        }

        try {
            if (SwingUtilities.isEventDispatchThread()) {
                showOnEdt()
            } else {
                runInterruptible(Dispatchers.IO) {
                    SwingUtilities.invokeAndWait { showOnEdt() }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        }
        return result
    }
}
