package com.example

import androidx.compose.animation.core.FastOutLinearInEasing
import com.example.ui.components.StudioMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Static source-scan and contract guard ensuring all Android and Desktop UI animation specs
 * route through [StudioMotion] instead of calling raw `tween(` or `spring(`.
 */
class StudioMotionTokenGuardTest {

    private val rawAnimationCallRegex = Regex("""\b(tween|spring)\s*(?:<[^>]+>)?\s*\(""")

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val androidSrc = File(dir, "app/src/main/java")
            val desktopSrc = File(dir, "desktop-windows/src/main/kotlin")
            if (androidSrc.isDirectory && desktopSrc.isDirectory) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate repository root containing app/src/main/java and desktop-windows/src/main/kotlin")
    }

    /**
     * Strips Kotlin line comments, block comments, and double-quoted string literals while
     * preserving newline counts so reported line numbers stay accurate.
     */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    while (i < n && source[i] != '\n') {
                        out.append(' ')
                        i++
                    }
                }
                c == '/' && next == '*' -> {
                    out.append("  ")
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        val cur = source[i]
                        val nxt = if (i + 1 < n) source[i + 1] else '\u0000'
                        if (cur == '/' && nxt == '*') {
                            depth++
                            out.append("  ")
                            i += 2
                        } else if (cur == '*' && nxt == '/') {
                            depth--
                            out.append("  ")
                            i += 2
                        } else {
                            out.append(if (cur == '\n') '\n' else ' ')
                            i++
                        }
                    }
                }
                c == '"' && next == '"' && i + 2 < n && source[i + 2] == '"' -> {
                    out.append("   ")
                    i += 3
                    while (i < n) {
                        if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                            out.append("   ")
                            i += 3
                            break
                        }
                        out.append(if (source[i] == '\n') '\n' else ' ')
                        i++
                    }
                }
                c == '"' -> {
                    out.append(' ')
                    i++
                    while (i < n) {
                        val cur = source[i]
                        if (cur == '\\' && i + 1 < n) {
                            out.append("  ")
                            i += 2
                            continue
                        }
                        out.append(if (cur == '\n') '\n' else ' ')
                        i++
                        if (cur == '"') break
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    @Test
    fun noRawTweenOrSpringCallsExistOutsideStudioMotion() {
        val repoRoot = resolveRepoRoot()
        val sourceRoots = listOf(
            File(repoRoot, "app/src/main/java"),
            File(repoRoot, "desktop-windows/src/main/kotlin")
        )

        val violations = mutableListOf<String>()
        var scannedCount = 0

        for (root in sourceRoots) {
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .forEach { file ->
                    scannedCount++
                    if (file.name == "StudioMotion.kt") return@forEach

                    val sanitized = stripCommentsAndStrings(file.readText(Charsets.UTF_8))
                    sanitized.lines().forEachIndexed { zeroIdx, line ->
                        val match = rawAnimationCallRegex.find(line)
                        if (match != null) {
                            val relPath = file.relativeTo(repoRoot).path.replace('\\', '/')
                            violations.add("$relPath:${zeroIdx + 1}: raw ${match.groupValues[1]}(...) call -> ${line.trim()}")
                        }
                    }
                }
        }

        assertTrue("Expected to scan Kotlin source files across Android & Desktop", scannedCount >= 30)

        if (violations.isNotEmpty()) {
            fail(
                "Found ${violations.size} raw tween()/spring() call(s) outside StudioMotion.kt. " +
                    "Route all UI animations through StudioMotion tokens:\n" +
                    violations.joinToString("\n")
            )
        }
    }

    @Test
    fun studioMotionTokensHonorDurationCapAndFasterExitContract() {
        assertTrue("MICRO_MS exceeds 220ms cap", StudioMotion.MICRO_MS <= 220)
        assertTrue("SHORT_IN_MS exceeds 220ms cap", StudioMotion.SHORT_IN_MS <= 220)
        assertTrue("MEDIUM_IN_MS exceeds 220ms cap", StudioMotion.MEDIUM_IN_MS <= 220)
        assertTrue("PAGE_IN_MS exceeds 220ms cap", StudioMotion.PAGE_IN_MS <= 220)
        assertTrue("THEME_MS exceeds 220ms cap", StudioMotion.THEME_MS <= 220)

        fun assertFasterExit(label: String, enterMs: Int, exitMs: Int) {
            val reduction = (enterMs - exitMs).toDouble() / enterMs.toDouble()
            assertTrue(
                "$label exit ($exitMs ms) must be 25%-35% faster than enter ($enterMs ms), got ${(reduction * 100).toInt()}%",
                reduction in 0.25..0.35
            )
        }

        assertFasterExit("short", StudioMotion.SHORT_IN_MS, StudioMotion.SHORT_OUT_MS)
        assertFasterExit("medium", StudioMotion.MEDIUM_IN_MS, StudioMotion.MEDIUM_OUT_MS)
        assertFasterExit("page", StudioMotion.PAGE_IN_MS, StudioMotion.PAGE_OUT_MS)

        assertEquals(FastOutLinearInEasing, StudioMotion.shortOutTween<Float>().easing)
        assertEquals(FastOutLinearInEasing, StudioMotion.mediumOutTween<Float>().easing)
        assertEquals(FastOutLinearInEasing, StudioMotion.pageOutTween<Float>().easing)
    }
}
