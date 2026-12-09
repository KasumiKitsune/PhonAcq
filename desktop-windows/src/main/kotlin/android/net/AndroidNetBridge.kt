@file:Suppress("PackageDirectoryMismatch")

package android.net

import java.io.File
import java.net.URI
import java.net.URLDecoder

class Uri private constructor(
    private val fileRef: File?,
    private val rawUriString: String
) {
    val scheme: String?
        get() = when {
            fileRef != null -> "file"
            rawUriString.contains("://") -> rawUriString.substringBefore("://").takeIf { it.isNotBlank() }
            else -> extractOpaqueScheme(rawUriString)
        }

    val path: String?
        get() = fileRef?.absolutePath
            ?: runCatching { URI(rawUriString).path }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: rawUriString.takeIf { it.isNotBlank() }

    fun toFile(): File? = fileRef ?: run {
        if (rawUriString.isBlank() || hasNonFileScheme(rawUriString)) null else File(rawUriString)
    }

    override fun toString(): String = fileRef?.absolutePath ?: rawUriString

    companion object {
        private fun extractOpaqueScheme(uriString: String): String? {
            val trimmed = uriString.trim()
            val colonIdx = trimmed.indexOf(':')
            // Windows drive letters like C:\... have colonIdx == 1, not a URI scheme
            if (colonIdx <= 1) return null
            val candidate = trimmed.substring(0, colonIdx)
            val valid = candidate.first().isLetter() &&
                candidate.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
            return if (valid) candidate else null
        }

        private fun hasNonFileScheme(uriString: String): Boolean {
            val trimmed = uriString.trim()
            if (trimmed.startsWith("file:", ignoreCase = true)) return false
            if (trimmed.contains("://")) return true
            return extractOpaqueScheme(trimmed) != null
        }

        fun fromFile(file: File): Uri = Uri(file, file.toURI().toString())

        fun parse(uriString: String): Uri {
            val trimmed = uriString.trim()
            if (trimmed.isEmpty()) return Uri(null, uriString)
            if (trimmed.startsWith("file:", ignoreCase = true)) {
                val decodedFile = runCatching { File(URI(trimmed)) }.getOrNull()
                    ?: runCatching {
                        val stripped = trimmed
                            .removePrefix("file://")
                            .removePrefix("FILE://")
                            .removePrefix("file:")
                            .removePrefix("FILE:")
                        val decoded = URLDecoder.decode(stripped, Charsets.UTF_8.name())
                        val normalized = if (decoded.length >= 3 && decoded[0] == '/' && decoded[2] == ':') {
                            decoded.substring(1)
                        } else {
                            decoded
                        }
                        File(normalized)
                    }.getOrNull()
                return Uri(decodedFile, uriString)
            }
            if (hasNonFileScheme(trimmed)) {
                return Uri(null, uriString)
            }
            return Uri(File(trimmed), uriString)
        }
    }
}
