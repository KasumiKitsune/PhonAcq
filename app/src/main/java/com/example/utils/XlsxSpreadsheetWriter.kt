package com.example.utils

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory
import kotlin.math.max
import kotlin.math.min
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/**
 * Pure-Kotlin Office Open XML (.xlsx) workbook writer and reader.
 * Zero external dependencies; compatible with Excel, WPS, Numbers, LibreOffice, Python openpyxl, and R readxl.
 */
object XlsxSpreadsheetWriter {

    data class SheetSpec(
        val name: String,
        val headers: List<String>,
        val rows: List<List<Any?>>
    )

    private const val STYLE_DEFAULT = 0
    private const val STYLE_HEADER = 1
    private const val STYLE_INT = 2
    private const val STYLE_FLOAT_2 = 3
    private const val STYLE_FLOAT_4 = 4
    private const val MAX_EXCEL_COL_INDEX = 16383 // Excel XFD (0-based)
    private const val MAX_XLSX_TOTAL_BYTES = 32 * 1024 * 1024
    private const val MAX_XLSX_ENTRY_BYTES = 16 * 1024 * 1024
    private const val MAX_XLSX_ENTRY_COUNT = 256
    private const val MAX_XLSX_SHARED_STRINGS = 500_000
    private const val MAX_XLSX_ROWS = 200_000

    fun toByteArray(sheets: List<SheetSpec>): ByteArray {
        val baos = ByteArrayOutputStream()
        writeWorkbook(baos, sheets)
        return baos.toByteArray()
    }

    fun writeWorkbook(outputStream: OutputStream, sheets: List<SheetSpec>) {
        val effectiveSheets = if (sheets.isEmpty()) {
            listOf(SheetSpec(name = "Sheet1", headers = emptyList(), rows = emptyList()))
        } else {
            sheets
        }

        // Deduplicate & sanitize sheet names (Excel max 31 chars, no : \ / ? * [ ])
        val usedNames = HashSet<String>()
        val safeSheetNames = effectiveSheets.mapIndexed { idx, spec ->
            var base = sanitizeSheetName(spec.name).ifBlank { "Sheet${idx + 1}" }
            if (base.length > 31) base = base.take(31)
            var candidate = base
            var suffix = 2
            while (!usedNames.add(candidate.lowercase(Locale.ROOT))) {
                val tail = "_$suffix"
                candidate = base.take(31 - tail.length) + tail
                suffix++
            }
            candidate
        }

        // Collect Shared Strings table so every spreadsheet reader (including SpreadsheetWordImporter) parses cells natively
        val sharedStringIndex = LinkedHashMap<String, Int>()
        var totalStringRefs = 0
        fun internString(raw: String): Int {
            totalStringRefs++
            val clean = sanitizeXmlChars(raw)
            return sharedStringIndex.getOrPut(clean) { sharedStringIndex.size }
        }

        // Pre-intern all headers and string cells so sharedStrings.xml is complete
        for (sheet in effectiveSheets) {
            for (h in sheet.headers) {
                internString(h)
            }
            for (row in sheet.rows) {
                for (cell in row) {
                    when (cell) {
                        null -> Unit
                        is Byte, is Short, is Int, is Long -> Unit
                        is Float -> if (!cell.isFinite()) internString("")
                        is Double -> if (!cell.isFinite()) internString("")
                        is Boolean -> internString(if (cell) "TRUE" else "FALSE")
                        else -> {
                            val s = cell.toString()
                            if (s.isNotEmpty()) internString(s)
                        }
                    }
                }
            }
        }

        // Wrap outputStream in a non-closing proxy so ZipOutputStream.close() releases its native
        // zlib Deflater via def.end() without closing the caller's underlying stream.
        val nonClosingOut = object : FilterOutputStream(outputStream) {
            override fun write(b: ByteArray, off: Int, len: Int) {
                out.write(b, off, len)
            }

            override fun close() {
                out.flush()
            }
        }
        ZipOutputStream(nonClosingOut).use { zos ->
            // 1. [Content_Types].xml
            putXmlEntry(zos, "[Content_Types].xml", buildContentTypesXml(effectiveSheets.size))

            // 2. _rels/.rels
            putXmlEntry(zos, "_rels/.rels", buildRootRelsXml())

            // 3. xl/workbook.xml
            putXmlEntry(zos, "xl/workbook.xml", buildWorkbookXml(safeSheetNames))

            // 4. xl/_rels/workbook.xml.rels
            putXmlEntry(zos, "xl/_rels/workbook.xml.rels", buildWorkbookRelsXml(effectiveSheets.size))

            // 5. xl/styles.xml
            putXmlEntry(zos, "xl/styles.xml", buildStylesXml())

            // 6. xl/sharedStrings.xml
            putXmlEntry(
                zos,
                "xl/sharedStrings.xml",
                buildSharedStringsXml(sharedStringIndex.keys.toList(), totalStringRefs)
            )

            // 7. xl/worksheets/sheet{i}.xml
            effectiveSheets.forEachIndexed { index, spec ->
                val sheetXml = buildWorksheetXml(spec, sharedStringIndex, sheetIndex = index)
                putXmlEntry(zos, "xl/worksheets/sheet${index + 1}.xml", sheetXml)
            }

            zos.finish()
        }
    }

    private fun putXmlEntry(zos: ZipOutputStream, entryName: String, xmlContent: String) {
        zos.putNextEntry(ZipEntry(entryName))
        zos.write(xmlContent.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun buildContentTypesXml(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        append("""<Default Extension="xml" ContentType="application/xml"/>""")
        append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        for (i in 1..sheetCount) {
            append("""<Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        append("""<Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>""")
        append("""</Types>""")
    }

    private fun buildRootRelsXml(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>""" +
            """</Relationships>"""

    private fun buildWorkbookXml(sheetNames: List<String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")
        append("""<sheets>""")
        sheetNames.forEachIndexed { idx, name ->
            val sheetId = idx + 1
            append("""<sheet name="${escapeXml(name)}" sheetId="$sheetId" r:id="rId$sheetId"/>""")
        }
        append("""</sheets>""")
        append("""</workbook>""")
    }

    private fun buildWorkbookRelsXml(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for (i in 1..sheetCount) {
            append("""<Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""")
        }
        val stylesId = sheetCount + 1
        val sstId = sheetCount + 2
        append("""<Relationship Id="rId$stylesId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        append("""<Relationship Id="rId$sstId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>""")
        append("""</Relationships>""")
    }

    private fun buildStylesXml(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
            """<numFmts count="2">""" +
            """<numFmt numFmtId="164" formatCode="0.00"/>""" +
            """<numFmt numFmtId="165" formatCode="0.0000"/>""" +
            """</numFmts>""" +
            """<fonts count="2">""" +
            """<font><sz val="11"/><color rgb="FF1F2937"/><name val="Calibri"/></font>""" +
            """<font><b/><sz val="11"/><color rgb="FF0F172A"/><name val="Calibri"/></font>""" +
            """</fonts>""" +
            """<fills count="3">""" +
            """<fill><patternFill patternType="none"/></fill>""" +
            """<fill><patternFill patternType="gray125"/></fill>""" +
            """<fill><patternFill patternType="solid"><fgColor rgb="FFEAF1F8"/><bgColor indexed="64"/></patternFill></fill>""" +
            """</fills>""" +
            """<borders count="2">""" +
            """<border><left/><right/><top/><bottom/><diagonal/></border>""" +
            """<border><left/><right/><top/><bottom style="thin"><color rgb="FFCBD5E1"/></bottom><diagonal/></border>""" +
            """</borders>""" +
            """<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""" +
            """<cellXfs count="5">""" +
            // 0: default text / general
            """<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            // 1: bold header with soft blue-gray fill & thin bottom border
            """<xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            // 2: integer
            """<xf numFmtId="1" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            // 3: 2-decimal float
            """<xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            // 4: 4-decimal float
            """<xf numFmtId="165" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyAlignment="1"><alignment vertical="center"/></xf>""" +
            """</cellXfs>""" +
            """</styleSheet>"""

    private fun buildSharedStringsXml(uniqueStrings: List<String>, totalCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="$totalCount" uniqueCount="${uniqueStrings.size}">""")
        for (str in uniqueStrings) {
            val preserve = str.startsWith(" ") || str.endsWith(" ") || str.contains('\n') || str.contains('\t')
            if (preserve) {
                append("""<si><t xml:space="preserve">${escapeXml(str)}</t></si>""")
            } else {
                append("""<si><t>${escapeXml(str)}</t></si>""")
            }
        }
        append("""</sst>""")
    }

    private fun buildWorksheetXml(
        spec: SheetSpec,
        sharedStringIndex: Map<String, Int>,
        sheetIndex: Int = 0
    ): String {
        val colCount = max(
            spec.headers.size,
            spec.rows.maxOfOrNull { it.size } ?: 0
        )

        // Compute CJK-aware auto column widths
        val colMaxVisualWidth = IntArray(max(1, colCount)) { 10 }
        spec.headers.forEachIndexed { c, header ->
            colMaxVisualWidth[c] = max(colMaxVisualWidth[c], estimateVisualWidth(header) + 4)
        }
        for (row in spec.rows) {
            row.forEachIndexed { c, cell ->
                if (c < colMaxVisualWidth.size && cell != null) {
                    val text = when (cell) {
                        is Float -> if (cell.isFinite()) String.format(Locale.US, "%.2f", cell) else ""
                        is Double -> if (cell.isFinite()) String.format(Locale.US, "%.2f", cell) else ""
                        else -> cell.toString()
                    }
                    colMaxVisualWidth[c] = max(colMaxVisualWidth[c], min(56, estimateVisualWidth(text) + 3))
                }
            }
        }

        val hasHeader = spec.headers.isNotEmpty()
        val totalRows = (if (hasHeader) 1 else 0) + spec.rows.size
        val lastColRef = columnName(max(0, colCount - 1))
        val lastRowNum = max(1, totalRows)

        return buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
            append("""<dimension ref="A1:$lastColRef$lastRowNum"/>""")
            val tabSelectedAttr = if (sheetIndex == 0) """ tabSelected="1"""" else ""
            if (hasHeader) {
                append("""<sheetViews><sheetView$tabSelectedAttr workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>""")
            } else {
                append("""<sheetViews><sheetView$tabSelectedAttr workbookViewId="0"/></sheetViews>""")
            }
            append("""<sheetFormatPr defaultRowHeight="18"/>""")
            if (colCount > 0) {
                append("""<cols>""")
                for (c in 0 until colCount) {
                    val idx1 = c + 1
                    val width = colMaxVisualWidth[c].coerceIn(10, 58)
                    append("""<col min="$idx1" max="$idx1" width="$width" customWidth="1"/>""")
                }
                append("""</cols>""")
            }
            append("""<sheetData>""")
            var currentRowNum = 1
            if (hasHeader) {
                append("""<row r="1" ht="22" customHeight="1">""")
                spec.headers.forEachIndexed { c, header ->
                    val ref = "${columnName(c)}1"
                    val clean = sanitizeXmlChars(header)
                    val sstIdx = sharedStringIndex[clean] ?: 0
                    append("""<c r="$ref" s="$STYLE_HEADER" t="s"><v>$sstIdx</v></c>""")
                }
                append("""</row>""")
                currentRowNum++
            }
            for (row in spec.rows) {
                append("""<row r="$currentRowNum">""")
                row.forEachIndexed { c, cell ->
                    val ref = "${columnName(c)}$currentRowNum"
                    appendCellXml(this, ref, cell, sharedStringIndex)
                }
                append("""</row>""")
                currentRowNum++
            }
            append("""</sheetData>""")
            append("""</worksheet>""")
        }
    }

    private fun appendCellXml(
        sb: StringBuilder,
        cellRef: String,
        value: Any?,
        sharedStringIndex: Map<String, Int>
    ) {
        when (value) {
            null -> Unit
            is Byte, is Short, is Int, is Long -> {
                sb.append("""<c r="$cellRef" s="$STYLE_INT" t="n"><v>$value</v></c>""")
            }
            is Float -> {
                if (value.isFinite()) {
                    val formatted = trimTrailingZeroes(String.format(Locale.US, "%.4f", value))
                    val style = if (kotlin.math.abs(value) < 10f && value != value.toInt().toFloat()) STYLE_FLOAT_4 else STYLE_FLOAT_2
                    sb.append("""<c r="$cellRef" s="$style" t="n"><v>$formatted</v></c>""")
                }
            }
            is Double -> {
                if (value.isFinite()) {
                    val formatted = trimTrailingZeroes(String.format(Locale.US, "%.4f", value))
                    val style = if (kotlin.math.abs(value) < 10.0 && value != value.toInt().toDouble()) STYLE_FLOAT_4 else STYLE_FLOAT_2
                    sb.append("""<c r="$cellRef" s="$style" t="n"><v>$formatted</v></c>""")
                }
            }
            is Boolean -> {
                val clean = if (value) "TRUE" else "FALSE"
                val sstIdx = sharedStringIndex[clean] ?: 0
                sb.append("""<c r="$cellRef" s="$STYLE_DEFAULT" t="s"><v>$sstIdx</v></c>""")
            }
            else -> {
                val clean = sanitizeXmlChars(value.toString())
                if (clean.isNotEmpty()) {
                    val sstIdx = sharedStringIndex[clean]
                    if (sstIdx != null) {
                        sb.append("""<c r="$cellRef" s="$STYLE_DEFAULT" t="s"><v>$sstIdx</v></c>""")
                    } else {
                        sb.append("""<c r="$cellRef" s="$STYLE_DEFAULT" t="inlineStr"><is><t xml:space="preserve">${escapeXml(clean)}</t></is></c>""")
                    }
                }
            }
        }
    }

    private fun trimTrailingZeroes(numStr: String): String {
        if (!numStr.contains('.')) return numStr
        var s = numStr.trimEnd('0')
        if (s.endsWith('.')) s = s.dropLast(1)
        return if (s.isEmpty() || s == "-") "0" else s
    }

    private fun estimateVisualWidth(text: String): Int {
        var w = 0
        for (ch in text) {
            w += if (ch.code > 0x2E7F) 2 else 1
        }
        return w
    }

    fun columnName(colIndexZeroBased: Int): String {
        var idx = colIndexZeroBased
        val sb = StringBuilder()
        while (idx >= 0) {
            sb.insert(0, ('A'.code + (idx % 26)).toChar())
            idx = (idx / 26) - 1
        }
        return sb.toString()
    }

    fun columnIndexFromRef(cellRef: String): Int {
        var col = 0
        var hasLetters = false
        for (ch in cellRef) {
            val digit = when (ch) {
                in 'A'..'Z' -> ch - 'A' + 1
                in 'a'..'z' -> ch - 'a' + 1
                else -> break
            }
            hasLetters = true
            if (col > (MAX_EXCEL_COL_INDEX + 1 - digit) / 26) {
                return -1
            }
            col = col * 26 + digit
        }
        if (!hasLetters) return 0
        val zeroBased = col - 1
        return if (zeroBased in 0..MAX_EXCEL_COL_INDEX) zeroBased else -1
    }

    private fun sanitizeSheetName(raw: String): String {
        return sanitizeXmlChars(raw)
            .replace(Regex("""[:\\/?*\[\]]"""), "_")
            .trim()
            .trim('\'')
    }

    fun sanitizeXmlChars(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val valid = cp == 0x9 || cp == 0xA || cp == 0xD ||
                (cp in 0x20..0xD7FF) ||
                (cp in 0xE000..0xFFFD) ||
                (cp in 0x10000..0x10FFFF)
            if (valid) {
                sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    private fun escapeXml(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    // ==================== Lightweight Pure-Kotlin Reader (Archive Import & Tests) ====================

    /**
     * Reads all sheets of an `.xlsx` byte array as an ordered map of `sheetName -> rows`.
     * Enforces strict ZIP decompression budgets and uses streaming SAX XML parsing
     * (works in both Android runtime and pure JVM / Desktop without DOM memory bloat).
     */
    fun readAllSheets(xlsxBytes: ByteArray): LinkedHashMap<String, List<List<String>>> {
        val entries = HashMap<String, ByteArray>()
        var totalDecompressedBytes = 0
        var entryCount = 0

        val zipReadOk = runCatching {
            ZipInputStream(ByteArrayInputStream(xlsxBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (++entryCount > MAX_XLSX_ENTRY_COUNT) {
                        return@runCatching false
                    }
                    if (!entry.isDirectory) {
                        val normName = TeprojParser.normalizeArchivePath(entry.name)
                        val isRelevant = normName == "xl/workbook.xml" ||
                            normName == "xl/_rels/workbook.xml.rels" ||
                            normName == "xl/sharedStrings.xml" ||
                            (normName.startsWith("xl/worksheets/") && normName.endsWith(".xml"))
                        if (isRelevant) {
                            val remaining = (MAX_XLSX_TOTAL_BYTES - totalDecompressedBytes).coerceAtLeast(0)
                            val entryCap = minOf(MAX_XLSX_ENTRY_BYTES, remaining)
                            val data = readZipEntryStrict(zis, entryCap) ?: return@runCatching false
                            totalDecompressedBytes += data.size
                            entries[normName] = data
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            true
        }.getOrDefault(false)

        if (!zipReadOk) {
            return LinkedHashMap()
        }

        val sharedStrings = entries["xl/sharedStrings.xml"]
            ?.let { parseSharedStringsXml(it) }
            ?: emptyList()

        val relTargets = entries["xl/_rels/workbook.xml.rels"]
            ?.let { parseRelationshipsXml(it) }
            ?: emptyMap()

        val sheetSpecs = entries["xl/workbook.xml"]
            ?.let { parseWorkbookSheetEntries(it) }
            ?: emptyList()

        val result = LinkedHashMap<String, List<List<String>>>()
        var sheetCounter = 1
        for ((rawName, rId) in sheetSpecs) {
            val targetPath = (if (rId != null) relTargets[rId] else null)
                ?: "xl/worksheets/sheet$sheetCounter.xml"
            val sheetXmlBytes = entries[targetPath]
            if (sheetXmlBytes != null) {
                result[rawName] = parseWorksheetXml(sheetXmlBytes, sharedStrings)
            }
            sheetCounter++
        }

        if (result.isEmpty()) {
            val fallback = entries["xl/worksheets/sheet1.xml"]
            if (fallback != null) {
                result["Sheet1"] = parseWorksheetXml(fallback, sharedStrings)
            }
        }
        return result
    }

    fun readSheetRows(xlsxBytes: ByteArray, sheetIndex: Int = 0): List<List<String>> {
        val sheets = readAllSheets(xlsxBytes).values.toList()
        return sheets.getOrElse(sheetIndex) { emptyList() }
    }

    private fun readZipEntryStrict(input: InputStream, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        val baos = ByteArrayOutputStream(minOf(maxBytes, 65536))
        val buf = ByteArray(16384)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            baos.write(buf, 0, read)
        }
        return baos.toByteArray()
    }

    private val XML_NUMERIC_ENTITY_REGEX = Regex("&#(?:[xX]([0-9A-Fa-f]+)|([0-9]+));")

    internal fun sanitizeInvalidXmlNumericEntities(xmlBytes: ByteArray): ByteArray {
        var hasNumericEntity = false
        for (i in 0 until xmlBytes.size - 1) {
            if (xmlBytes[i] == '&'.code.toByte() && xmlBytes[i + 1] == '#'.code.toByte()) {
                hasNumericEntity = true
                break
            }
        }
        if (!hasNumericEntity) return xmlBytes
        val raw = String(xmlBytes, Charsets.UTF_8)
        var changed = false
        val cleaned = XML_NUMERIC_ENTITY_REGEX.replace(raw) { mr ->
            val hex = mr.groupValues[1]
            val cp = if (hex.isNotEmpty()) {
                hex.toIntOrNull(16)
            } else {
                mr.groupValues[2].toIntOrNull(10)
            }
            val valid = cp != null &&
                Character.isValidCodePoint(cp) &&
                (cp == 0x9 || cp == 0xA || cp == 0xD ||
                    (cp in 0x20..0xD7FF) ||
                    (cp in 0xE000..0xFFFD) ||
                    (cp in 0x10000..0x10FFFF))
            if (valid) {
                mr.value
            } else {
                changed = true
                ""
            }
        }
        return if (changed) cleaned.toByteArray(Charsets.UTF_8) else xmlBytes
    }

    private fun createSafeSaxParser() = SAXParserFactory.newInstance().apply {
        isNamespaceAware = false
        try { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) } catch (_: Exception) {}
        try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Exception) {}
        try { setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (_: Exception) {}
        try { setFeature("http://xml.org/sax/features/external-parameter-entities", false) } catch (_: Exception) {}
    }.newSAXParser()

    private fun parseRelationshipsXml(xmlBytes: ByteArray): Map<String, String> {
        val relTargets = HashMap<String, String>()
        runCatching {
            createSafeSaxParser().parse(ByteArrayInputStream(xmlBytes), object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                    if (qName.substringAfter(':') != "Relationship") return
                    val id = attributes.getValue("Id")?.takeIf { it.isNotEmpty() } ?: return
                    val target = attributes.getValue("Target")?.takeIf { it.isNotEmpty() } ?: return
                    val normalized = when {
                        target.startsWith("/xl/") -> target.removePrefix("/")
                        target.startsWith("xl/") -> target
                        else -> "xl/${target.removePrefix("/")}"
                    }
                    relTargets[id] = normalized
                }
            })
        }
        return relTargets
    }

    private fun parseWorkbookSheetEntries(xmlBytes: ByteArray): List<Pair<String, String?>> {
        val sheets = ArrayList<Pair<String, String?>>()
        runCatching {
            createSafeSaxParser().parse(ByteArrayInputStream(xmlBytes), object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                    if (qName.substringAfter(':') != "sheet") return
                    val name = attributes.getValue("name")?.takeIf { it.isNotEmpty() }
                        ?: "Sheet${sheets.size + 1}"
                    val rId = attributes.getValue("r:id") ?: attributes.getValue("id")
                    sheets.add(name to rId)
                }
            })
        }
        return sheets
    }

    private fun parseSharedStringsXml(xmlBytes: ByteArray): List<String> {
        val items = ArrayList<String>()
        runCatching {
            createSafeSaxParser().parse(ByteArrayInputStream(sanitizeInvalidXmlNumericEntities(xmlBytes)), object : DefaultHandler() {
                private var inSi = false
                private var skipDepth = 0
                private var inT = false
                private val sb = StringBuilder()

                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                    val local = qName.substringAfter(':')
                    if (local == "si") {
                        inSi = true
                        skipDepth = 0
                        inT = false
                        sb.setLength(0)
                    } else if (inSi) {
                        if (local == "rPh" || local == "phoneticPr") {
                            skipDepth++
                        } else if (skipDepth == 0 && local == "t") {
                            inT = true
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inSi && skipDepth == 0 && inT) {
                        sb.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String) {
                    val local = qName.substringAfter(':')
                    if (local == "t") {
                        inT = false
                    } else if (skipDepth > 0 && (local == "rPh" || local == "phoneticPr")) {
                        skipDepth--
                    } else if (local == "si" && inSi) {
                        inSi = false
                        if (items.size < MAX_XLSX_SHARED_STRINGS) {
                            items.add(sb.toString())
                        }
                    }
                }
            })
        }
        return items
    }

    private fun parseWorksheetXml(xmlBytes: ByteArray, sharedStrings: List<String>): List<List<String>> {
        val rows = ArrayList<List<String>>()
        runCatching {
            createSafeSaxParser().parse(ByteArrayInputStream(sanitizeInvalidXmlNumericEntities(xmlBytes)), object : DefaultHandler() {
                private var inRow = false
                private var inCell = false
                private var skipDepth = 0
                private var inV = false
                private var inT = false
                private var cellColIdx = -1
                private var cellType: String? = null
                private var sequentialCol = 0
                private var maxCol = -1
                private val cellValuesByCol = HashMap<Int, String>()
                private val valBuf = StringBuilder()

                override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                    val local = qName.substringAfter(':')
                    when (local) {
                        "row" -> {
                            inRow = true
                            cellValuesByCol.clear()
                            maxCol = -1
                            sequentialCol = 0
                        }
                        "c" -> if (inRow) {
                            val ref = attributes.getValue("r")
                            val colIdx = if (!ref.isNullOrBlank()) columnIndexFromRef(ref) else sequentialCol
                            if (colIdx !in 0..MAX_EXCEL_COL_INDEX) {
                                cellColIdx = -1
                                inCell = false
                                return
                            }
                            cellColIdx = colIdx
                            sequentialCol = colIdx + 1
                            cellType = attributes.getValue("t")
                            inCell = true
                            skipDepth = 0
                            inV = false
                            inT = false
                            valBuf.setLength(0)
                        }
                        "rPh", "phoneticPr" -> if (inCell && cellColIdx >= 0) {
                            skipDepth++
                        }
                        "v" -> if (inCell && cellColIdx >= 0 && skipDepth == 0) {
                            inV = true
                            valBuf.setLength(0)
                        }
                        "t" -> if (inCell && cellColIdx >= 0 && skipDepth == 0 && cellType == "inlineStr") {
                            inT = true
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inCell && cellColIdx >= 0 && skipDepth == 0 && (inV || (inT && cellType == "inlineStr"))) {
                        valBuf.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String) {
                    val local = qName.substringAfter(':')
                    when (local) {
                        "v" -> inV = false
                        "t" -> inT = false
                        "rPh", "phoneticPr" -> if (skipDepth > 0) skipDepth--
                        "c" -> {
                            if (inCell && cellColIdx in 0..MAX_EXCEL_COL_INDEX) {
                                val raw = valBuf.toString()
                                val resolved = when (cellType) {
                                    "s" -> {
                                        val idx = raw.trim().toIntOrNull()
                                        if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else ""
                                    }
                                    "inlineStr" -> raw
                                    "b" -> {
                                        val t = raw.trim()
                                        if (t == "1" || t.equals("true", ignoreCase = true)) "TRUE" else "FALSE"
                                    }
                                    else -> raw
                                }
                                if (resolved.isNotEmpty()) {
                                    cellValuesByCol[cellColIdx] = resolved
                                    if (cellColIdx > maxCol) maxCol = cellColIdx
                                }
                            }
                            inCell = false
                            cellColIdx = -1
                            skipDepth = 0
                            inV = false
                            inT = false
                        }
                        "row" -> {
                            if (inRow && maxCol in 0..MAX_EXCEL_COL_INDEX && rows.size < MAX_XLSX_ROWS) {
                                rows.add(MutableList(maxCol + 1) { c -> cellValuesByCol[c].orEmpty() })
                            }
                            inRow = false
                        }
                    }
                }
            })
        }
        return rows
    }
}
