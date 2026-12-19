package com.example

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import com.example.ui.components.DesktopAdaptiveState
import com.example.ui.components.desktopHandCursor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static source audit and unit tests ensuring all desktop-visible interactive buttons and
 * clickables across `app/src/main/java` and `desktop-windows/src/main/kotlin` use Studio
 * wrappers or explicit desktop hand cursor modifiers.
 */
class DesktopHandCursorAuditTest {

    @Test
    fun allInteractiveButtonsAndClickablesHaveDesktopHandCursor() {
        val repoRoot = resolveRepoRoot()
        val sourceRoots = listOf(
            File(repoRoot, "app/src/main/java"),
            File(repoRoot, "desktop-windows/src/main/kotlin")
        )
        assertTrue(
            "Expected both Android and Desktop source roots to exist under ${repoRoot.absolutePath}",
            sourceRoots.all { it.isDirectory }
        )

        val violations = mutableListOf<String>()
        var scannedFiles = 0

        sourceRoots.forEach { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.path }
                .forEach { file ->
                    scannedFiles++
                    val relPath = file.relativeTo(repoRoot).invariantSeparatorsPath
                    violations += auditKotlinSource(relPath, file.readText())
                }
        }

        assertTrue("Expected to scan Kotlin source files", scannedFiles > 0)
        assertTrue(
            "Found ${violations.size} interactive control(s) missing desktop hand cursor handling:\n" +
                violations.joinToString("\n"),
            violations.isEmpty()
        )
    }

    @Test
    fun auditCatchesRawMaterialButtonRegression() {
        val sample = """
            package com.example.ui.screens

            import androidx.compose.material3.Button
            import androidx.compose.material3.IconButton
            import androidx.compose.material3.TextButton
            import androidx.compose.runtime.Composable

            @Composable
            fun SampleScreen() {
                Button(onClick = {}) {}
                TextButton(onClick = {}) {}
                IconButton(onClick = {}) {}
            }
        """.trimIndent()

        val violations = auditKotlinSource("app/src/main/java/com/example/ui/screens/SampleScreen.kt", sample)
        assertEquals(
            "Expected audit to flag all 3 raw Material 3 buttons, got: $violations",
            3,
            violations.size
        )
        assertTrue(violations.any { it.contains("Button") })
        assertTrue(violations.any { it.contains("TextButton") })
        assertTrue(violations.any { it.contains("IconButton") })
    }

    @Test
    fun auditCatchesRawClickableRegression() {
        val sample = """
            package com.example.ui.screens

            import androidx.compose.foundation.clickable
            import androidx.compose.foundation.layout.Box
            import androidx.compose.runtime.Composable
            import androidx.compose.ui.Modifier

            @Composable
            fun SampleClickable() {
                Box(modifier = Modifier.clickable { })
                Box(modifier = Modifier.clickable(enabled = true, onClick = {}))
            }
        """.trimIndent()

        val violations = auditKotlinSource("app/src/main/java/com/example/ui/screens/SampleClickable.kt", sample)
        assertEquals(
            "Expected audit to flag both raw .clickable calls, got: $violations",
            2,
            violations.size
        )
        assertTrue(violations.all { it.contains(".clickable") })
    }

    @Test
    fun auditCatchesFabAndDropdownWithoutCursorRegression() {
        val sample = """
            package com.example.ui.screens

            import androidx.compose.material3.DropdownMenuItem
            import androidx.compose.material3.FloatingActionButton
            import androidx.compose.runtime.Composable

            @Composable
            fun SampleControls() {
                FloatingActionButton(onClick = {}) {}
                DropdownMenuItem(text = {}, onClick = {})
            }
        """.trimIndent()

        val violations = auditKotlinSource("app/src/main/java/com/example/ui/screens/SampleControls.kt", sample)
        assertEquals(
            "Expected audit to flag FAB and DropdownMenuItem missing desktop cursor, got: $violations",
            2,
            violations.size
        )
    }

    @Test
    fun auditAllowsStudioWrappersAndStudioClickable() {
        val sample = """
            package com.example.ui.screens

            import androidx.compose.foundation.layout.Box
            import androidx.compose.material3.DropdownMenuItem
            import androidx.compose.material3.FloatingActionButton
            import androidx.compose.runtime.Composable
            import androidx.compose.ui.Modifier
            import com.example.ui.components.StudioButton
            import com.example.ui.components.StudioIconButton
            import com.example.ui.components.StudioTextButton
            import com.example.ui.components.desktopHandCursor
            import com.example.ui.components.studioClickable

            @Composable
            fun CompliantScreen() {
                // Comments mentioning Button() or .clickable {} must be ignored
                val note = "Button() and .clickable {}"
                StudioButton(onClick = {}) {}
                StudioTextButton(onClick = {}) {}
                StudioIconButton(onClick = {}) {}
                Box(modifier = Modifier.studioClickable { })
                FloatingActionButton(onClick = {}, modifier = Modifier.desktopHandCursor()) {}
                DropdownMenuItem(text = {}, modifier = Modifier.desktopHandCursor(), onClick = {})
            }
        """.trimIndent()

        val violations = auditKotlinSource("app/src/main/java/com/example/ui/screens/CompliantScreen.kt", sample)
        assertTrue("Expected zero violations for compliant screen, got: $violations", violations.isEmpty())
    }

    @Test
    fun desktopHandCursorIsNoOpOnAndroidAndTogglesHandVsDefaultOnDesktop() {
        val previous = DesktopAdaptiveState.isDesktopPlatform
        try {
            DesktopAdaptiveState.isDesktopPlatform = false
            assertEquals(
                "Android must receive an unmodified Modifier",
                Modifier,
                Modifier.desktopHandCursor(enabled = true)
            )
            assertEquals(
                "Android disabled must also receive an unmodified Modifier",
                Modifier,
                Modifier.desktopHandCursor(enabled = false)
            )

            DesktopAdaptiveState.isDesktopPlatform = true
            val enabledModifier = Modifier.desktopHandCursor(enabled = true)
            val disabledModifier = Modifier.desktopHandCursor(enabled = false)

            assertNotEquals("Desktop enabled should attach pointerHoverIcon", Modifier, enabledModifier)
            assertNotEquals("Desktop disabled should attach pointerHoverIcon(Default)", Modifier, disabledModifier)
            assertNotEquals(
                "Desktop enabled (Hand) and disabled (Default) modifiers must differ",
                enabledModifier,
                disabledModifier
            )
            assertTrue(
                "Enabled desktop modifier should reference PointerIcon.Hand or differ from Default",
                enabledModifier.toString().contains("Hand") || enabledModifier != disabledModifier
            )
            assertTrue(
                "Disabled desktop modifier should reference PointerIcon.Default or differ from Hand",
                disabledModifier.toString().contains("Default") || enabledModifier != disabledModifier
            )
        } finally {
            DesktopAdaptiveState.isDesktopPlatform = previous
        }
    }

    companion object {
        private val RAW_BUTTON_REGEX = Regex(
            """(?<![A-Za-z0-9_\.])(Button|TextButton|FilledTonalButton|OutlinedButton|ElevatedButton|IconButton|FilledTonalIconButton|OutlinedIconButton|FilledIconButton|IconToggleButton)\s*\("""
        )
        private val RAW_CLICKABLE_REGEX = Regex("""\.clickable\s*[\(\{]""")
        private val COMBINED_CLICKABLE_REGEX = Regex("""\.combinedClickable\s*[\(\{]""")
        private val CURSOR_REQUIRED_CALL_REGEX = Regex(
            """(?<![A-Za-z0-9_\.])(FloatingActionButton|SmallFloatingActionButton|LargeFloatingActionButton|ExtendedFloatingActionButton|DropdownMenuItem)\s*\("""
        )
        private val CURSOR_HANDLER_REGEX = Regex("""\b(desktopHandCursor|pointerHoverIcon|studioTactile)\b""")

        internal fun resolveRepoRoot(): File {
            var current = File(System.getProperty("user.dir") ?: ".").canonicalFile
            repeat(5) {
                if (File(current, "app/src/main/java").isDirectory &&
                    File(current, "desktop-windows/src/main/kotlin").isDirectory
                ) {
                    return current
                }
                current = current.parentFile ?: return@repeat
            }
            error("Could not locate PhonAcq repository root from user.dir=${System.getProperty("user.dir")}")
        }

        internal fun auditKotlinSource(relativePath: String, source: String): List<String> {
            val sanitized = stripCommentsAndStrings(source)
            val normalizedPath = relativePath.replace('\\', '/')
            val violations = mutableListOf<String>()

            val allowRawButtons = normalizedPath.endsWith("ui/components/StudioButtons.kt")
            val allowRawClickable = normalizedPath.endsWith("ui/components/DesktopAdaptiveState.kt")

            if (!allowRawButtons) {
                for (match in RAW_BUTTON_REGEX.findAll(sanitized)) {
                    val line = lineNumberAt(sanitized, match.range.first)
                    val symbol = match.groupValues[1]
                    violations += "$normalizedPath:$line: Raw Material 3 '$symbol(...)' should use its Studio* wrapper"
                }
            }

            if (!allowRawClickable) {
                for (match in RAW_CLICKABLE_REGEX.findAll(sanitized)) {
                    val line = lineNumberAt(sanitized, match.range.first)
                    violations += "$normalizedPath:$line: Raw '.clickable' should use '.studioClickable'"
                }
            }

            for (match in COMBINED_CLICKABLE_REGEX.findAll(sanitized)) {
                val start = (match.range.first - 240).coerceAtLeast(0)
                val end = (match.range.last + 240).coerceAtMost(sanitized.length)
                val window = sanitized.substring(start, end)
                if (!CURSOR_HANDLER_REGEX.containsMatchIn(window)) {
                    val line = lineNumberAt(sanitized, match.range.first)
                    violations += "$normalizedPath:$line: '.combinedClickable' is missing '.desktopHandCursor()'"
                }
            }

            for (match in CURSOR_REQUIRED_CALL_REGEX.findAll(sanitized)) {
                val openParenIdx = sanitized.indexOf('(', match.range.first)
                val callSlice = extractBalancedParenSlice(sanitized, openParenIdx)
                if (!CURSOR_HANDLER_REGEX.containsMatchIn(callSlice)) {
                    val line = lineNumberAt(sanitized, match.range.first)
                    val symbol = match.groupValues[1]
                    violations += "$normalizedPath:$line: '$symbol(...)' is missing desktop hand cursor handling"
                }
            }

            return violations
        }

        private fun lineNumberAt(text: String, offset: Int): Int {
            var line = 1
            for (i in 0 until offset.coerceAtMost(text.length)) {
                if (text[i] == '\n') line++
            }
            return line
        }

        private fun extractBalancedParenSlice(text: String, openParenIdx: Int): String {
            if (openParenIdx < 0 || openParenIdx >= text.length || text[openParenIdx] != '(') return ""
            var depth = 0
            for (i in openParenIdx until text.length) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return text.substring(openParenIdx, i + 1)
                    }
                }
            }
            return text.substring(openParenIdx)
        }

        /**
         * Replaces comments and string/char literals with spaces while preserving newlines
         * so regex checks only inspect executable Kotlin code and keep exact line numbers.
         */
        internal fun stripCommentsAndStrings(code: String): String {
            val sb = StringBuilder(code.length)
            var i = 0
            val n = code.length
            while (i < n) {
                val c = code[i]
                when {
                    c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                        while (i < n && code[i] != '\n') {
                            sb.append(' ')
                            i++
                        }
                    }
                    c == '/' && i + 1 < n && code[i + 1] == '*' -> {
                        sb.append("  ")
                        i += 2
                        var depth = 1
                        while (i < n && depth > 0) {
                            when {
                                code[i] == '/' && i + 1 < n && code[i + 1] == '*' -> {
                                    depth++
                                    sb.append("  ")
                                    i += 2
                                }
                                code[i] == '*' && i + 1 < n && code[i + 1] == '/' -> {
                                    depth--
                                    sb.append("  ")
                                    i += 2
                                }
                                code[i] == '\n' -> {
                                    sb.append('\n')
                                    i++
                                }
                                else -> {
                                    sb.append(' ')
                                    i++
                                }
                            }
                        }
                    }
                    i + 2 < n && code[i] == '"' && code[i + 1] == '"' && code[i + 2] == '"' -> {
                        sb.append("   ")
                        i += 3
                        while (i < n) {
                            if (i + 2 < n && code[i] == '"' && code[i + 1] == '"' && code[i + 2] == '"') {
                                sb.append("   ")
                                i += 3
                                while (i < n && code[i] == '"') {
                                    sb.append(' ')
                                    i++
                                }
                                break
                            }
                            sb.append(if (code[i] == '\n') '\n' else ' ')
                            i++
                        }
                    }
                    c == '"' -> {
                        sb.append(' ')
                        i++
                        while (i < n) {
                            if (code[i] == '\\' && i + 1 < n) {
                                sb.append("  ")
                                i += 2
                            } else if (code[i] == '"') {
                                sb.append(' ')
                                i++
                                break
                            } else {
                                sb.append(if (code[i] == '\n') '\n' else ' ')
                                i++
                            }
                        }
                    }
                    c == '\'' -> {
                        sb.append(' ')
                        i++
                        while (i < n) {
                            if (code[i] == '\\' && i + 1 < n) {
                                sb.append("  ")
                                i += 2
                            } else if (code[i] == '\'') {
                                sb.append(' ')
                                i++
                                break
                            } else {
                                sb.append(if (code[i] == '\n') '\n' else ' ')
                                i++
                            }
                        }
                    }
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            return sb.toString()
        }
    }
}
