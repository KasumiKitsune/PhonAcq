package com.example.ui.components

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Pure finite-math helpers for Compose Desktop scrollbar adapters.
 *
 * Prevents Compose Multiplatform 1.7.3's `LazyGridScrollbarAdapter.averageVisibleLineSize()` bug
 * where trailing `LazyGridItemInfo.UnknownRow (-1)` / `UnknownColumn (-1)` items during column-count
 * reflow + `Modifier.animateItem()` yield `lineCount = (-1) - 0 + 1 = 0`, dividing by zero into
 * `Infinity` / `NaN`, which then flows through `SliderAdapter.getPosition()` into
 * `Double.roundToInt()` and crashes with `IllegalArgumentException: Cannot round NaN value.`.
 */
object ScrollbarSafeMath {

    data class VisibleGridItemMetric(
        val index: Int,
        val line: Int,
        val crossSlot: Int,
        val mainAxisOffset: Int,
        val mainAxisSize: Int
    )

    data class VisibleListItemMetric(
        val index: Int,
        val mainAxisOffset: Int,
        val mainAxisSize: Int
    )

    data class SafeScrollbarMetrics(
        val viewportSize: Double,
        val contentSize: Double,
        val scrollOffset: Double,
        val averageLineSize: Double,
        val slotsPerLine: Int,
        val totalLines: Int
    ) {
        val maxScrollOffset: Double
            get() = max(0.0, contentSize - viewportSize)
    }

    fun computeGridMetrics(
        visibleItems: List<VisibleGridItemMetric>,
        totalItemsCount: Int,
        viewportSizePx: Int,
        mainAxisSpacingPx: Int,
        contentPaddingPx: Int,
        fallbackSlotsPerLine: Int = 1
    ): SafeScrollbarMetrics {
        val viewport = viewportSizePx.coerceAtLeast(0).toDouble()
        val spacing = mainAxisSpacingPx.coerceAtLeast(0)
        val padding = contentPaddingPx.coerceAtLeast(0)
        val fallbackSlots = fallbackSlotsPerLine.coerceAtLeast(1)

        if (totalItemsCount <= 0 || visibleItems.isEmpty()) {
            return SafeScrollbarMetrics(
                viewportSize = viewport,
                contentSize = viewport,
                scrollOffset = 0.0,
                averageLineSize = 1.0,
                slotsPerLine = fallbackSlots,
                totalLines = 0
            )
        }

        // Filter out UnknownRow / UnknownColumn (< 0) from BOTH head AND tail (and any middle animating items)
        val known = visibleItems.filter { it.line >= 0 }
        if (known.isEmpty()) {
            val estItemSize = visibleItems
                .map { it.mainAxisSize }
                .filter { it > 0 }
                .takeIf { it.isNotEmpty() }
                ?.average()
                ?.takeIf { it.isFinite() && it >= 1.0 }
                ?: 1.0
            val estTotalLines = ceil(totalItemsCount.toDouble() / fallbackSlots.toDouble()).toInt().coerceAtLeast(1)
            val estContent = sanitizeNonNegativeFinite(
                estItemSize * estTotalLines + spacing * (estTotalLines - 1).coerceAtLeast(0) + padding,
                fallback = viewport
            ).coerceAtLeast(viewport)
            return SafeScrollbarMetrics(
                viewportSize = viewport,
                contentSize = estContent,
                scrollOffset = 0.0,
                averageLineSize = estItemSize,
                slotsPerLine = fallbackSlots,
                totalLines = estTotalLines
            )
        }

        var firstLine = Int.MAX_VALUE
        var lastLine = Int.MIN_VALUE
        var maxCrossSlot = -1
        for (item in known) {
            if (item.line < firstLine) firstLine = item.line
            if (item.line > lastLine) lastLine = item.line
            if (item.crossSlot > maxCrossSlot) maxCrossSlot = item.crossSlot
        }

        var firstLineOffset = Int.MAX_VALUE
        var lastLineEnd = Int.MIN_VALUE
        var sizeSum = 0L
        var sizeCount = 0
        for (item in known) {
            if (item.line == firstLine && item.mainAxisOffset < firstLineOffset) {
                firstLineOffset = item.mainAxisOffset
            }
            if (item.line == lastLine) {
                val end = item.mainAxisOffset + item.mainAxisSize.coerceAtLeast(0)
                if (end > lastLineEnd) lastLineEnd = end
            }
            if (item.mainAxisSize > 0) {
                sizeSum += item.mainAxisSize
                sizeCount++
            }
        }

        val lineSpan = (lastLine - firstLine + 1).coerceAtLeast(1)
        val rawSpanPx = (lastLineEnd - firstLineOffset - (lineSpan - 1) * spacing).toDouble()
        val fallbackAvgSize = if (sizeCount > 0) (sizeSum.toDouble() / sizeCount.toDouble()) else 1.0
        val avgLineSize = (rawSpanPx / lineSpan.toDouble())
            .takeIf { it.isFinite() && it >= 1.0 }
            ?: fallbackAvgSize.takeIf { it.isFinite() && it >= 1.0 }
            ?: 1.0

        val slotsPerLine = max(1, maxCrossSlot + 1)
        val totalLines = max(
            lastLine + 1,
            ((totalItemsCount + slotsPerLine - 1) / slotsPerLine).coerceAtLeast(1)
        )

        val rawContentSize = avgLineSize * totalLines.toDouble() +
            spacing.toDouble() * (totalLines - 1).coerceAtLeast(0).toDouble() +
            padding.toDouble()
        val contentSize = sanitizeNonNegativeFinite(rawContentSize, fallback = viewport).coerceAtLeast(viewport)
        val maxScroll = max(0.0, contentSize - viewport)

        val rawOffset = firstLine.toDouble() * (avgLineSize + spacing.toDouble()) - firstLineOffset.toDouble()
        val scrollOffset = if (rawOffset.isFinite()) rawOffset.coerceIn(0.0, maxScroll) else 0.0

        return SafeScrollbarMetrics(
            viewportSize = viewport,
            contentSize = contentSize,
            scrollOffset = scrollOffset,
            averageLineSize = avgLineSize,
            slotsPerLine = slotsPerLine,
            totalLines = totalLines
        )
    }

    fun computeListMetrics(
        visibleItems: List<VisibleListItemMetric>,
        totalItemsCount: Int,
        viewportSizePx: Int,
        mainAxisSpacingPx: Int,
        contentPaddingPx: Int
    ): SafeScrollbarMetrics {
        val viewport = viewportSizePx.coerceAtLeast(0).toDouble()
        val spacing = mainAxisSpacingPx.coerceAtLeast(0)
        val padding = contentPaddingPx.coerceAtLeast(0)

        if (totalItemsCount <= 0 || visibleItems.isEmpty()) {
            return SafeScrollbarMetrics(
                viewportSize = viewport,
                contentSize = viewport,
                scrollOffset = 0.0,
                averageLineSize = 1.0,
                slotsPerLine = 1,
                totalLines = 0
            )
        }

        val first = visibleItems.first()
        val last = visibleItems.last()
        val count = visibleItems.size.coerceAtLeast(1)
        val rawSpanPx = (last.mainAxisOffset + last.mainAxisSize.coerceAtLeast(0) - first.mainAxisOffset - (count - 1) * spacing).toDouble()
        val fallbackAvg = visibleItems
            .map { it.mainAxisSize }
            .filter { it > 0 }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.takeIf { it.isFinite() && it >= 1.0 }
            ?: 1.0
        val avgLineSize = (rawSpanPx / count.toDouble())
            .takeIf { it.isFinite() && it >= 1.0 }
            ?: fallbackAvg

        val totalLines = totalItemsCount.coerceAtLeast(1)
        val rawContentSize = avgLineSize * totalLines.toDouble() +
            spacing.toDouble() * (totalLines - 1).coerceAtLeast(0).toDouble() +
            padding.toDouble()
        val contentSize = sanitizeNonNegativeFinite(rawContentSize, fallback = viewport).coerceAtLeast(viewport)
        val maxScroll = max(0.0, contentSize - viewport)

        val rawOffset = first.index.coerceAtLeast(0).toDouble() * (avgLineSize + spacing.toDouble()) - first.mainAxisOffset.toDouble()
        val scrollOffset = if (rawOffset.isFinite()) rawOffset.coerceIn(0.0, maxScroll) else 0.0

        return SafeScrollbarMetrics(
            viewportSize = viewport,
            contentSize = contentSize,
            scrollOffset = scrollOffset,
            averageLineSize = avgLineSize,
            slotsPerLine = 1,
            totalLines = totalLines
        )
    }

    /**
     * Simulates Compose Desktop's `SliderAdapter` position & thumbSize math so unit tests can
     * verify finite output directly without needing Skiko/AWT.
     */
    fun computeSliderThumbRange(
        metrics: SafeScrollbarMetrics,
        trackSizePx: Int,
        minThumbHeightPx: Float
    ): Pair<Double, Double> {
        val track = trackSizePx.coerceAtLeast(0).toDouble()
        val visiblePart = if (metrics.contentSize <= 0.0) {
            1.0
        } else {
            min(1.0, metrics.viewportSize / metrics.contentSize)
        }
        val thumbSize = max(track * visiblePart, minThumbHeightPx.toDouble())
        val maxScroll = metrics.maxScrollOffset
        val scrollScale = if (maxScroll <= 0.0) 1.0 else (track - thumbSize) / maxScroll
        val position = scrollScale * metrics.scrollOffset
        return position to thumbSize
    }

    private fun sanitizeNonNegativeFinite(value: Double, fallback: Double): Double {
        return if (value.isFinite() && value >= 0.0) value else max(0.0, if (fallback.isFinite()) fallback else 0.0)
    }
}
