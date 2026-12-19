package com.example

import com.example.ui.theme.DefaultPhonAcqExtendedShapes
import com.example.ui.theme.PhonAcqShapes
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Static regression guard ensuring all non-test Kotlin UI sources across Android (`app`) and
 * Desktop (`desktop-windows`) consume theme shape tokens (`MaterialTheme.shapes`, `CircleShape`,
 * or `LocalPhonAcqExtendedShapes`) rather than hardcoding raw `RoundedCornerShape(` literals.
 *
 * The sole permitted definition site is `app/src/main/java/com/example/ui/theme/Color.kt`.
 */
class ShapeTokenGuardTest {

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "app/src/main/java").isDirectory &&
                File(dir, "desktop-windows/src/main/kotlin").isDirectory
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Unable to locate PhonAcq repository root from user.dir=${System.getProperty("user.dir")}")
    }

    private fun stripKotlinCommentsPreservingLines(source: String): String {
        val sb = StringBuilder(source.length)
        var i = 0
        val n = source.length
        var inBlockComment = false
        var inString = false
        var inTripleString = false

        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'

            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false
                    sb.append("  ")
                    i += 2
                } else {
                    sb.append(if (c == '\n') '\n' else ' ')
                    i++
                }
                continue
            }

            if (inTripleString) {
                if (c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                    inTripleString = false
                    sb.append("\"\"\"")
                    i += 3
                } else {
                    sb.append(c)
                    i++
                }
                continue
            }

            if (inString) {
                sb.append(c)
                if (c == '\\' && i + 1 < n) {
                    sb.append(source[i + 1])
                    i += 2
                } else {
                    if (c == '"') inString = false
                    i++
                }
                continue
            }

            if (c == '/' && next == '/') {
                while (i < n && source[i] != '\n') {
                    sb.append(' ')
                    i++
                }
                continue
            }

            if (c == '/' && next == '*') {
                inBlockComment = true
                sb.append("  ")
                i += 2
                continue
            }

            if (c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                inTripleString = true
                sb.append("\"\"\"")
                i += 3
                continue
            }

            if (c == '"') {
                inString = true
                sb.append(c)
                i++
                continue
            }

            sb.append(c)
            i++
        }
        return sb.toString()
    }

    @Test
    fun noHardcodedRoundedCornerShapeOutsideThemeTokens() {
        val repoRoot = findRepoRoot()
        val allowedPath = "app/src/main/java/com/example/ui/theme/Color.kt"
        val scanRoots = listOf(
            File(repoRoot, "app/src/main"),
            File(repoRoot, "desktop-windows/src/main")
        )

        var scannedFiles = 0
        val violations = mutableListOf<String>()

        for (scanRoot in scanRoots) {
            assertTrue("Expected source root to exist: ${scanRoot.path}", scanRoot.isDirectory)
            scanRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .forEach { file ->
                    scannedFiles++
                    val relPath = file.relativeTo(repoRoot).invariantSeparatorsPath
                    if (relPath == allowedPath) return@forEach

                    val rawLines = file.readLines(Charsets.UTF_8)
                    val strippedLines = stripKotlinCommentsPreservingLines(rawLines.joinToString("\n")).split("\n")
                    strippedLines.forEachIndexed { idx, line ->
                        if (line.contains("RoundedCornerShape(")) {
                            val original = rawLines.getOrElse(idx) { line }.trim()
                            violations.add("$relPath:${idx + 1}: $original")
                        }
                    }
                }
        }

        assertTrue("Expected to scan Kotlin UI source files, but scanned $scannedFiles", scannedFiles >= 50)
        if (violations.isNotEmpty()) {
            fail(
                buildString {
                    appendLine("Found ${violations.size} hardcoded RoundedCornerShape( call(s) outside $allowedPath.")
                    appendLine("Use MaterialTheme.shapes, CircleShape, or LocalPhonAcqExtendedShapes.current instead:")
                    violations.forEach { appendLine("  - $it") }
                }
            )
        }
    }

    @Test
    fun themeShapeTokensAndExtendedShapesAreDefined() {
        assertNotNull(PhonAcqShapes.extraSmall)
        assertNotNull(PhonAcqShapes.small)
        assertNotNull(PhonAcqShapes.medium)
        assertNotNull(PhonAcqShapes.large)
        assertNotNull(PhonAcqShapes.extraLarge)

        assertNotNull(DefaultPhonAcqExtendedShapes.topMedium)
        assertNotNull(DefaultPhonAcqExtendedShapes.bottomMedium)
        assertNotNull(DefaultPhonAcqExtendedShapes.topLarge)
        assertNotNull(DefaultPhonAcqExtendedShapes.bottomLarge)
        assertNotNull(DefaultPhonAcqExtendedShapes.topExtraLarge)
        assertNotNull(DefaultPhonAcqExtendedShapes.bottomExtraLarge)
    }
}
