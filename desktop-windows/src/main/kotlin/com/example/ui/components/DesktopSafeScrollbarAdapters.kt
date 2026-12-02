package com.example.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.v2.ScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Finite-safe Compose Desktop [ScrollbarAdapter] for [LazyGridState].
 *
 * Replaces Compose Multiplatform 1.7.3's `LazyGridScrollbarAdapter`, which crashes with
 * `IllegalArgumentException: Cannot round NaN value.` whenever `visibleItemsInfo` ends with an
 * animating/reflowing item whose `row == LazyGridItemInfo.UnknownRow (-1)` (e.g. when a
 * multi-column `LazyVerticalGrid` narrows into 1 column as a docked side panel expands).
 */
class SafeLazyGridScrollbarAdapter(
    private val scrollState: LazyGridState
) : ScrollbarAdapter {

    private var lastKnownSlotsPerLine: Int = 1

    private fun computeMetrics(): ScrollbarSafeMath.SafeScrollbarMetrics {
        val info = scrollState.layoutInfo
        val isVertical = info.orientation == Orientation.Vertical
        val viewportPx = if (isVertical) info.viewportSize.height else info.viewportSize.width
        val items = info.visibleItemsInfo.map { item ->
            ScrollbarSafeMath.VisibleGridItemMetric(
                index = item.index,
                line = if (isVertical) item.row else item.column,
                crossSlot = if (isVertical) item.column else item.row,
                mainAxisOffset = if (isVertical) item.offset.y else item.offset.x,
                mainAxisSize = if (isVertical) item.size.height else item.size.width
            )
        }
        val metrics = ScrollbarSafeMath.computeGridMetrics(
            visibleItems = items,
            totalItemsCount = info.totalItemsCount,
            viewportSizePx = viewportPx,
            mainAxisSpacingPx = info.mainAxisItemSpacing,
            contentPaddingPx = info.beforeContentPadding + info.afterContentPadding,
            fallbackSlotsPerLine = lastKnownSlotsPerLine
        )
        if (metrics.slotsPerLine >= 1) {
            lastKnownSlotsPerLine = metrics.slotsPerLine
        }
        return metrics
    }

    override val scrollOffset: Double
        get() = computeMetrics().scrollOffset

    override val contentSize: Double
        get() = computeMetrics().contentSize

    override val viewportSize: Double
        get() = computeMetrics().viewportSize

    override suspend fun scrollTo(scrollOffset: Double) {
        if (!scrollOffset.isFinite()) return
        val metrics = computeMetrics()
        val target = scrollOffset.coerceIn(0.0, metrics.maxScrollOffset)
        val delta = target - metrics.scrollOffset
        if (!delta.isFinite()) return
        if (abs(delta) <= metrics.viewportSize) {
            scrollState.scrollBy(delta.toFloat())
        } else {
            val spacing = scrollState.layoutInfo.mainAxisItemSpacing.coerceAtLeast(0).toDouble()
            val stride = (metrics.averageLineSize + spacing).coerceAtLeast(1.0)
            val totalLines = metrics.totalLines.coerceAtLeast(1)
            val lineIndex = (target / stride).toInt().coerceIn(0, totalLines - 1)
            val lineOffset = (target - lineIndex * stride).toInt().coerceAtLeast(0)
            val totalItems = scrollState.layoutInfo.totalItemsCount
            if (totalItems > 0) {
                val itemIndex = (lineIndex * metrics.slotsPerLine.coerceAtLeast(1)).coerceIn(0, totalItems - 1)
                scrollState.scrollToItem(itemIndex, lineOffset)
            }
        }
    }
}

/**
 * Finite-safe Compose Desktop [ScrollbarAdapter] for [LazyListState].
 */
class SafeLazyListScrollbarAdapter(
    private val scrollState: LazyListState
) : ScrollbarAdapter {

    private fun computeMetrics(): ScrollbarSafeMath.SafeScrollbarMetrics {
        val info = scrollState.layoutInfo
        val isVertical = info.orientation == Orientation.Vertical
        val viewportPx = if (isVertical) info.viewportSize.height else info.viewportSize.width
        val items = info.visibleItemsInfo.map { item ->
            ScrollbarSafeMath.VisibleListItemMetric(
                index = item.index,
                mainAxisOffset = item.offset,
                mainAxisSize = item.size
            )
        }
        return ScrollbarSafeMath.computeListMetrics(
            visibleItems = items,
            totalItemsCount = info.totalItemsCount,
            viewportSizePx = viewportPx,
            mainAxisSpacingPx = info.mainAxisItemSpacing,
            contentPaddingPx = info.beforeContentPadding + info.afterContentPadding
        )
    }

    override val scrollOffset: Double
        get() = computeMetrics().scrollOffset

    override val contentSize: Double
        get() = computeMetrics().contentSize

    override val viewportSize: Double
        get() = computeMetrics().viewportSize

    override suspend fun scrollTo(scrollOffset: Double) {
        if (!scrollOffset.isFinite()) return
        val metrics = computeMetrics()
        val target = scrollOffset.coerceIn(0.0, metrics.maxScrollOffset)
        val delta = target - metrics.scrollOffset
        if (!delta.isFinite()) return
        if (abs(delta) <= metrics.viewportSize) {
            scrollState.scrollBy(delta.toFloat())
        } else {
            val spacing = scrollState.layoutInfo.mainAxisItemSpacing.coerceAtLeast(0).toDouble()
            val stride = (metrics.averageLineSize + spacing).coerceAtLeast(1.0)
            val totalItems = scrollState.layoutInfo.totalItemsCount
            if (totalItems > 0) {
                val itemIndex = (target / stride).toInt().coerceIn(0, totalItems - 1)
                val itemOffset = (target - itemIndex * stride).toInt().coerceAtLeast(0)
                scrollState.scrollToItem(itemIndex, itemOffset)
            }
        }
    }
}

/**
 * Finite-safe Compose Desktop [ScrollbarAdapter] for [ScrollState].
 */
class SafeScrollStateScrollbarAdapter(
    private val scrollState: ScrollState
) : ScrollbarAdapter {

    override val viewportSize: Double
        get() = scrollState.viewportSize.coerceAtLeast(0).toDouble()

    override val contentSize: Double
        get() {
            val vp = viewportSize
            val maxV = scrollState.maxValue
            if (maxV == Int.MAX_VALUE || maxV < 0) return vp
            return (maxV.toDouble() + vp).coerceAtLeast(vp)
        }

    override val scrollOffset: Double
        get() {
            val maxV = scrollState.maxValue
            if (maxV == Int.MAX_VALUE || maxV <= 0) return 0.0
            return scrollState.value.coerceIn(0, maxV).toDouble()
        }

    override suspend fun scrollTo(scrollOffset: Double) {
        if (!scrollOffset.isFinite()) return
        val maxV = scrollState.maxValue
        if (maxV == Int.MAX_VALUE || maxV <= 0) return
        val clamped = scrollOffset.coerceIn(0.0, maxV.toDouble())
        if (clamped.isFinite()) {
            scrollState.scrollTo(clamped.roundToInt().coerceIn(0, maxV))
        }
    }
}

@Composable
fun rememberSafeDesktopScrollbarAdapter(scrollState: LazyGridState): ScrollbarAdapter =
    remember(scrollState) { SafeLazyGridScrollbarAdapter(scrollState) }

@Composable
fun rememberSafeDesktopScrollbarAdapter(scrollState: LazyListState): ScrollbarAdapter =
    remember(scrollState) { SafeLazyListScrollbarAdapter(scrollState) }

@Composable
fun rememberSafeDesktopScrollbarAdapter(scrollState: ScrollState): ScrollbarAdapter =
    remember(scrollState) { SafeScrollStateScrollbarAdapter(scrollState) }
