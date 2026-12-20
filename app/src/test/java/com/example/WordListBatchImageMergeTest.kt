package com.example

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import com.example.data.ParsedWord
import com.example.ui.screens.BatchImageMergeResult
import com.example.ui.screens.WordEditorUiItem
import com.example.ui.screens.mergeBatchImportedImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

class WordListBatchImageMergeTest {

    private fun baselineLinearMerge(
        currentDrafts: List<WordEditorUiItem>,
        ingestedList: List<Pair<ParsedWord, String>>
    ): BatchImageMergeResult {
        val draftItems = currentDrafts.toMutableList()
        var matchedCount = 0
        var createdCount = 0
        val updatedIndicesInBatch = HashSet<Int>()
        for ((parsed, staged) in ingestedList) {
            val targetWordText = parsed.text.trim()
            val unpicturedMatchIdx = draftItems.indexOfFirst {
                it.text.trim() == targetWordText && it.imagePath.isBlank()
            }
            val matchIdx = if (unpicturedMatchIdx >= 0) {
                unpicturedMatchIdx
            } else {
                draftItems.indexOfFirst { idxItem ->
                    idxItem.text.trim() == targetWordText
                }.takeIf { it >= 0 && it !in updatedIndicesInBatch } ?: -1
            }

            if (matchIdx >= 0) {
                val existing = draftItems[matchIdx]
                draftItems[matchIdx] = existing.copy(
                    imagePath = staged,
                    remark = existing.remark.ifBlank { parsed.remark },
                    groupName = existing.groupName.ifBlank { parsed.groupName }
                )
                updatedIndicesInBatch.add(matchIdx)
                matchedCount++
            } else {
                draftItems.add(
                    WordEditorUiItem(
                        existingWordId = null,
                        text = targetWordText,
                        remark = parsed.remark,
                        groupName = parsed.groupName,
                        imagePath = staged
                    )
                )
                createdCount++
            }
        }
        return BatchImageMergeResult(
            items = draftItems,
            matchedCount = matchedCount,
            createdCount = createdCount
        )
    }

    private fun assertEquivalentMerge(
        baseline: BatchImageMergeResult,
        indexed: BatchImageMergeResult,
        initialSize: Int
    ) {
        assertEquals("matchedCount mismatch", baseline.matchedCount, indexed.matchedCount)
        assertEquals("createdCount mismatch", baseline.createdCount, indexed.createdCount)
        assertEquals("items size mismatch", baseline.items.size, indexed.items.size)
        for (i in baseline.items.indices) {
            val expected = baseline.items[i]
            val actual = indexed.items[i]
            if (i < initialSize) {
                assertEquals("localKey mismatch at $i", expected.localKey, actual.localKey)
            }
            assertEquals("existingWordId mismatch at $i", expected.existingWordId, actual.existingWordId)
            assertEquals("text mismatch at $i", expected.text, actual.text)
            assertEquals("remark mismatch at $i", expected.remark, actual.remark)
            assertEquals("groupName mismatch at $i", expected.groupName, actual.groupName)
            assertEquals("imagePath mismatch at $i", expected.imagePath, actual.imagePath)
        }
    }

    @Test
    fun `unpictured item takes priority over earlier pictured item and preserves metadata`() {
        val initialDrafts = listOf(
            WordEditorUiItem(
                localKey = "k0",
                existingWordId = 10L,
                text = "apple",
                remark = "existing-remark-0",
                groupName = "existing-group-0",
                imagePath = "old_0.jpg"
            ),
            WordEditorUiItem(
                localKey = "k1",
                existingWordId = 11L,
                text = "apple",
                remark = "",
                groupName = "group-1",
                imagePath = ""
            )
        )
        val ingested = listOf(
            ParsedWord(text = "apple", remark = "new-remark-1", groupName = "new-group-1") to "staged_1.jpg",
            ParsedWord(text = "apple", remark = "new-remark-2", groupName = "new-group-2") to "staged_2.jpg",
            ParsedWord(text = "apple", remark = "new-remark-3", groupName = "new-group-3") to "staged_3.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
        assertEquals(2, indexed.matchedCount)
        assertEquals(1, indexed.createdCount)
        // Index 1 (unpictured) matched first, filling blank remark while keeping non-blank groupName
        assertEquals("k1", indexed.items[1].localKey)
        assertEquals("staged_1.jpg", indexed.items[1].imagePath)
        assertEquals("new-remark-1", indexed.items[1].remark)
        assertEquals("group-1", indexed.items[1].groupName)
        // Index 0 (earlier pictured) matched second via fallback, preserving non-blank remark & groupName
        assertEquals("k0", indexed.items[0].localKey)
        assertEquals("staged_2.jpg", indexed.items[0].imagePath)
        assertEquals("existing-remark-0", indexed.items[0].remark)
        assertEquals("existing-group-0", indexed.items[0].groupName)
        // Third image appended because index 0 is already in updatedIndicesInBatch
        assertEquals("staged_3.jpg", indexed.items[2].imagePath)
        assertEquals("new-remark-3", indexed.items[2].remark)
    }

    @Test
    fun `unpictured duplicates are consumed in FIFO order`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "pear", imagePath = ""),
            WordEditorUiItem(localKey = "k1", existingWordId = 2L, text = "pear", imagePath = ""),
            WordEditorUiItem(localKey = "k2", existingWordId = 3L, text = "pear", imagePath = "")
        )
        val ingested = listOf(
            ParsedWord(text = "pear") to "p1.jpg",
            ParsedWord(text = "pear") to "p2.jpg",
            ParsedWord(text = "pear") to "p3.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
        assertEquals(3, indexed.matchedCount)
        assertEquals(0, indexed.createdCount)
        assertEquals("p1.jpg", indexed.items[0].imagePath)
        assertEquals("p2.jpg", indexed.items[1].imagePath)
        assertEquals("p3.jpg", indexed.items[2].imagePath)
    }

    @Test
    fun `single overwrite fallback blocks second overwrite across multiple pictured items`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "dog", imagePath = "old0.jpg"),
            WordEditorUiItem(localKey = "k1", existingWordId = 2L, text = "dog", imagePath = "old1.jpg")
        )
        val ingested = listOf(
            ParsedWord(text = "dog") to "new0.jpg",
            ParsedWord(text = "dog") to "new1.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
        assertEquals(1, indexed.matchedCount)
        assertEquals(1, indexed.createdCount)
        assertEquals("new0.jpg", indexed.items[0].imagePath)
        assertEquals("old1.jpg", indexed.items[1].imagePath)
        assertEquals("new1.jpg", indexed.items[2].imagePath)
    }

    @Test
    fun `repeated unmatched duplicates mirror original append then single fallback overwrite semantics`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "cat", imagePath = "cat.jpg")
        )
        val ingested = listOf(
            ParsedWord(text = "banana", remark = "r1", groupName = "g1") to "b1.jpg",
            ParsedWord(text = "banana", remark = "r2", groupName = "g2") to "b2.jpg",
            ParsedWord(text = "banana", remark = "r3", groupName = "g3") to "b3.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
        assertEquals(1, indexed.matchedCount)
        assertEquals(2, indexed.createdCount)
        assertEquals(3, indexed.items.size)
        assertEquals("b2.jpg", indexed.items[1].imagePath)
        assertEquals("r1", indexed.items[1].remark)
        assertEquals("b3.jpg", indexed.items[2].imagePath)
        assertEquals("r3", indexed.items[2].remark)
    }

    @Test
    fun `whitespace trimming matches untrimmed drafts and trims newly created entries`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "  茶  ", imagePath = ""),
            WordEditorUiItem(localKey = "k1", existingWordId = 2L, text = "  水 ", imagePath = "water_old.jpg")
        )
        val ingested = listOf(
            ParsedWord(text = "茶 ") to "tea.jpg",
            ParsedWord(text = " 水") to "water_new.jpg",
            ParsedWord(text = "  咖啡  ", remark = "drink") to "coffee.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
        assertEquals("  茶  ", indexed.items[0].text)
        assertEquals("tea.jpg", indexed.items[0].imagePath)
        assertEquals("  水 ", indexed.items[1].text)
        assertEquals("water_new.jpg", indexed.items[1].imagePath)
        assertEquals("咖啡", indexed.items[2].text)
        assertEquals("coffee.jpg", indexed.items[2].imagePath)
    }

    @Test
    fun `blank staged path keeps item eligible for unpictured lookup identically to linear scan`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "bird", imagePath = ""),
            WordEditorUiItem(localKey = "k1", existingWordId = 2L, text = "bird", imagePath = ""),
            WordEditorUiItem(localKey = "k2", existingWordId = 3L, text = "fish", imagePath = "fish_old.jpg")
        )
        val ingested = listOf(
            ParsedWord(text = "bird", remark = "r1") to "",
            ParsedWord(text = "bird", remark = "r2") to "bird_real.jpg",
            ParsedWord(text = "fish", remark = "f1") to "",
            ParsedWord(text = "fish", remark = "f2") to "fish_real.jpg",
            ParsedWord(text = "new_blank") to "",
            ParsedWord(text = "new_blank") to "new_real.jpg"
        )

        val baseline = baselineLinearMerge(initialDrafts, ingested)
        val indexed = mergeBatchImportedImages(initialDrafts, ingested)

        assertEquivalentMerge(baseline, indexed, initialDrafts.size)
    }

    @Test
    fun `empty ingested list returns unchanged drafts`() {
        val initialDrafts = listOf(
            WordEditorUiItem(localKey = "k0", existingWordId = 1L, text = "alpha", imagePath = "")
        )
        val indexed = mergeBatchImportedImages(initialDrafts, emptyList())
        assertEquals(0, indexed.matchedCount)
        assertEquals(0, indexed.createdCount)
        assertEquals(initialDrafts, indexed.items)
    }

    @Test
    fun `benchmark indexed merge vs baseline linear scan on M=2000 N=1000 and single snapshot commit`() {
        val wordCount = 2000
        val imageCount = 1000
        val initialDrafts = List(wordCount) { i ->
            WordEditorUiItem(
                localKey = "draft_bench_$i",
                existingWordId = i.toLong() + 1L,
                text = "  word_${i % 1500}  ",
                remark = if (i % 3 == 0) "rem_$i" else "",
                groupName = if (i % 4 == 0) "grp_${i % 10}" else "",
                imagePath = if (i % 5 == 0) "existing_$i.jpg" else ""
            )
        }
        val ingestedList = List(imageCount) { i ->
            val wordKey = when {
                i < 600 -> "word_${(i * 2) % 1500}"
                i < 850 -> "word_${i % 200}"
                else -> "brand_new_word_${i % 100}"
            }
            ParsedWord(
                text = " $wordKey ",
                remark = "imported_rem_$i",
                groupName = "imported_grp_${i % 5}"
            ) to "staged_$i.jpg"
        }

        // Warmup JVM JIT
        repeat(2) {
            mergeBatchImportedImages(initialDrafts.take(200), ingestedList.take(100))
            baselineLinearMerge(initialDrafts.take(200), ingestedList.take(100))
        }

        lateinit var baselineResult: BatchImageMergeResult
        val baselineNs = measureNanoTime {
            baselineResult = baselineLinearMerge(initialDrafts, ingestedList)
        }

        lateinit var indexedResult: BatchImageMergeResult
        val indexedNs = measureNanoTime {
            indexedResult = mergeBatchImportedImages(initialDrafts, ingestedList)
        }

        val baselineMs = baselineNs / 1_000_000.0
        val indexedMs = indexedNs / 1_000_000.0
        println(
            "BatchImageMergeBenchmark (M=$wordCount, N=$imageCount): " +
                "baseline=${"%.2f".format(baselineMs)}ms, indexed=${"%.2f".format(indexedMs)}ms"
        )

        assertEquivalentMerge(baselineResult, indexedResult, initialDrafts.size)
        assertTrue(
            "Expected indexed merge (${"%.2f".format(indexedMs)}ms) to complete under 200ms",
            indexedMs < 200.0
        )
        assertTrue(
            "Expected indexed merge (${"%.2f".format(indexedMs)}ms) to be faster than baseline (${"%.2f".format(baselineMs)}ms)",
            indexedNs < baselineNs
        )

        // Verify batched SnapshotStateList update performs a single snapshot commit
        val draftStateList = mutableStateListOf<WordEditorUiItem>().apply { addAll(initialDrafts) }
        Snapshot.sendApplyNotifications()
        var snapshotApplyCount = 0
        val observer = Snapshot.registerApplyObserver { changed, _ ->
            if (draftStateList in changed) {
                snapshotApplyCount++
            }
        }
        try {
            Snapshot.withMutableSnapshot {
                draftStateList.clear()
                draftStateList.addAll(indexedResult.items)
            }
        } finally {
            observer.dispose()
        }

        assertEquals("Expected exactly one snapshot apply commit", 1, snapshotApplyCount)
        assertEquals(indexedResult.items.size, draftStateList.size)
        assertEquals(indexedResult.items.first(), draftStateList.first())
        assertEquals(indexedResult.items.last(), draftStateList.last())
    }
}
