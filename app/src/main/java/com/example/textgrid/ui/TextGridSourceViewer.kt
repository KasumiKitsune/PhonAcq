package com.example.textgrid.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.textgrid.layout.TextGridSafeMath
import com.example.textgrid.model.SourceHighlightState
import com.example.textgrid.model.SourceSpanMap
import com.example.textgrid.model.TextGridDocument
import com.example.textgrid.model.TextGridSelection

/**
 * Derives a stable [SourceHighlightState] from [playheadTimeProvider] inside [derivedStateOf]
 * so intra-interval playback ticks do not invalidate callers when highlighted lines are unchanged.
 */
@Composable
internal fun rememberSourceHighlightState(
    spanMap: SourceSpanMap,
    doc: TextGridDocument,
    selection: TextGridSelection?,
    playheadTimeProvider: () -> Double?
): State<SourceHighlightState> {
    val latestPlayheadTimeProvider by rememberUpdatedState(playheadTimeProvider)
    return remember(selection, doc, spanMap) {
        derivedStateOf {
            spanMap.highlightStateFor(
                playheadSec = latestPlayheadTimeProvider(),
                selection = selection,
                doc = doc
            )
        }
    }
}

/**
 * Clean, refined read-only Praat TextGrid source code viewer:
 * - Virtualized [LazyColumn] rendering only visible rows with on-demand syntax highlighting
 * - Soft line-number gutter with visible vertical separator
 * - Restrained syntax coloring (keywords, strings, numeric timestamps, brackets)
 * - Soft highlight on active playback / selected source lines
 * - Uniform horizontal scroll width across rows + native text selection via [SelectionContainer]
 * - Strictly finite width/scroll math (zero NaN risk)
 */
@Composable
fun TextGridSourceViewer(
    sourceText: String,
    palette: TextGridScorePalette,
    highlightState: SourceHighlightState = SourceHighlightState.EMPTY,
    maxHeight: Dp = 320.dp,
    modifier: Modifier = Modifier
) {
    val lines = remember(sourceText) {
        sourceText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    }
    val maxLineChars = remember(lines) {
        lines.maxOfOrNull { it.length } ?: 0
    }
    val gutterWidth = remember(lines.size) {
        val digits = lines.size.coerceAtLeast(1).toString().length
        (digits * 8 + 18).coerceIn(34, 58).dp
    }

    val listState = rememberLazyListState()
    val hScroll = rememberScrollState()

    LaunchedEffect(highlightState.scrollToLine, lines.size) {
        val target = highlightState.scrollToLine ?: return@LaunchedEffect
        if (lines.isEmpty() || target !in 1..lines.size) return@LaunchedEffect
        val idx = (target - 1).coerceIn(0, lines.lastIndex)
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == idx }) {
            listState.animateScrollToItem((idx - 3).coerceAtLeast(0))
        }
    }

    val codeStyle = remember(palette) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            lineHeight = 18.sp,
            color = palette.ink
        )
    }
    val lineNumStyle = remember(palette) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            lineHeight = 18.sp,
            color = palette.codeLineNum,
            textAlign = TextAlign.End
        )
    }
    val activeLineNumStyle = remember(lineNumStyle, palette.selectionAccent) {
        lineNumStyle.copy(
            color = palette.selectionAccent,
            fontWeight = FontWeight.SemiBold
        )
    }

    val fontScale = TextGridSafeMath.safeCoerceIn(LocalDensity.current.fontScale, 1f, 3f, 1f)
    val estimatedCodeWidthDp = remember(maxLineChars, codeStyle.fontSize, fontScale) {
        val safeChars = TextGridSafeMath.safeAtLeast(maxLineChars.toFloat(), 0f)
        val safeFontSp = TextGridSafeMath.safeFinite(codeStyle.fontSize.value, 11.5f)
        ((safeChars * safeFontSp * 0.66f * fontScale) + 36f).dp
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .background(palette.codeBg)
            .let { base ->
                if (maxHeight != Dp.Unspecified) base.height(maxHeight) else base
            }
    ) {
        val containerWidthDp = if (maxWidth != Dp.Unspecified && maxWidth.value.isFinite()) {
            TextGridSafeMath.safeAtLeast(maxWidth.value, 240f).dp
        } else {
            360.dp
        }
        val viewportCodeWidthDp = TextGridSafeMath.safeAtLeast(
            containerWidthDp.value - gutterWidth.value - 0.75f,
            200f
        ).dp
        val uniformCodeWidthDp = estimatedCodeWidthDp.coerceAtLeast(viewportCodeWidthDp)

        SelectionContainer(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(vertical = 8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(
                    count = lines.size,
                    key = { it }
                ) { idx ->
                    val lineNum = idx + 1
                    val lineText = lines[idx]
                    val isActive = lineNum in highlightState.lines
                    val styled = remember(lineText, palette) {
                        highlightPraatSourceLine(lineText, palette)
                    }
                    SourceCodeLineRow(
                        lineNum = lineNum,
                        styledLine = styled,
                        isActive = isActive,
                        gutterWidth = gutterWidth,
                        uniformCodeWidthDp = uniformCodeWidthDp,
                        hScroll = hScroll,
                        palette = palette,
                        lineNumStyle = lineNumStyle,
                        activeLineNumStyle = activeLineNumStyle,
                        codeStyle = codeStyle
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceCodeLineRow(
    lineNum: Int,
    styledLine: AnnotatedString,
    isActive: Boolean,
    gutterWidth: Dp,
    uniformCodeWidthDp: Dp,
    hScroll: ScrollState,
    palette: TextGridScorePalette,
    lineNumStyle: TextStyle,
    activeLineNumStyle: TextStyle,
    codeStyle: TextStyle
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DisableSelection {
            Box(
                modifier = Modifier
                    .width(gutterWidth)
                    .fillMaxHeight()
                    .background(palette.codeGutterBg)
                    .let { m -> if (isActive) m.background(palette.codeActiveLineBg) else m }
                    .padding(end = 8.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Text(
                    text = lineNum.toString(),
                    style = if (isActive) activeLineNumStyle else lineNumStyle,
                    maxLines = 1
                )
            }
        }

        // Thin vertical separator (row uses IntrinsicSize.Min so fillMaxHeight renders properly)
        Box(
            modifier = Modifier
                .width(0.75.dp)
                .fillMaxHeight()
                .background(palette.gutterDivider)
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(if (isActive) palette.codeActiveLineBg else Color.Transparent)
                .horizontalScroll(hScroll),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = styledLine,
                style = codeStyle,
                softWrap = false,
                maxLines = 1,
                modifier = Modifier
                    .widthIn(min = uniformCodeWidthDp)
                    .padding(horizontal = 10.dp)
            )
        }
    }
}

private val PRAAT_KEY_PATTERN = Regex(
    """^(\s*)(File type|Object class|xmin|xmax|tiers\?|size|item|class|name|intervals|points|number|mark|text)(\s*)(\[[^\]]*])?(\s*=)?(.*)$"""
)
private val NUMBER_TOKEN_PATTERN = Regex("""(?<![A-Za-z_])-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b""")

private fun highlightPraatSourceLine(
    line: String,
    palette: TextGridScorePalette
): AnnotatedString {
    if (line.isEmpty()) return AnnotatedString(" ")
    return buildAnnotatedString {
        append(line)

        // 1. Structural Praat key + optional [index]
        val match = PRAAT_KEY_PATTERN.matchEntire(line)
        if (match != null) {
            val keyGroup = match.groups[2]
            if (keyGroup != null) {
                addStyle(
                    SpanStyle(color = palette.codeKeyword, fontWeight = FontWeight.Medium),
                    keyGroup.range.first,
                    keyGroup.range.last + 1
                )
            }
            val bracketGroup = match.groups[4]
            if (bracketGroup != null) {
                addStyle(
                    SpanStyle(color = palette.codeBracket),
                    bracketGroup.range.first,
                    bracketGroup.range.last + 1
                )
            }
        }

        // 2. Quoted strings (`"..."`, handling Praat doubled `""` escapes)
        val stringRanges = ArrayList<IntRange>()
        var i = 0
        val n = line.length
        while (i < n) {
            if (line[i] == '"') {
                val start = i
                i++
                while (i < n) {
                    if (line[i] == '"') {
                        if (i + 1 < n && line[i + 1] == '"') {
                            i += 2
                        } else {
                            i++
                            break
                        }
                    } else {
                        i++
                    }
                }
                stringRanges.add(start until i)
                addStyle(SpanStyle(color = palette.codeString), start, i)
            } else {
                i++
            }
        }

        // 3. Numeric literals outside quoted strings
        for (numMatch in NUMBER_TOKEN_PATTERN.findAll(line)) {
            val r = numMatch.range
            val insideString = stringRanges.any { r.first >= it.first && r.last <= it.last }
            if (!insideString) {
                addStyle(SpanStyle(color = palette.codeNumber), r.first, r.last + 1)
            }
        }
    }
}
