/*
 * Copyright (c) 2026 codex go — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.vision

import kotlin.math.min

/** Pure model-contract helpers shared by the ONNX runtime path and JVM tests. */
internal object PaddleOcrModelSupport {
    const val MAX_BATCH_ROWS = 8

    data class Batch(
        val width: Int,
        /** Rows that correspond to real input crops, in caller order. */
        val indices: List<Int>,
        /** Tensor batch dimension. Static-batch models may require duplicate padding rows. */
        val tensorRows: Int,
    )

    /**
     * Paddle metadata commonly stores one character per line under character. Some exports
     * omit metadata and ship the official dictionary as a UTF-8 sidecar. The CTC blank and space
     * classes are added here so output-vocabulary validation has one consistent convention.
     */
    fun dictionary(
        customMetadata: Map<String, String>,
        sidecarText: String? = null,
    ): List<String>? {
        val metadataText = listOf(
            "character", "characters", "character_dict", "character_dictionary", "dictionary",
        ).firstNotNullOfOrNull { key -> customMetadata.entries.firstOrNull { it.key.equals(key, true) }?.value }
            ?.takeIf { it.isNotBlank() }
        val source = metadataText ?: sidecarText?.takeIf { it.isNotBlank() } ?: return null
        val normalized = source.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val entries = if ('\n' in normalized) {
            normalized.trimEnd('\n').split('\n')
        } else {
            normalized.codePoints().toArray().map { String(Character.toChars(it)) }
        }
        if (entries.isEmpty() || entries.any { it.isEmpty() || it.length > 32 }) return null
        return buildList(entries.size + 2) {
            add("") // CTC blank
            addAll(entries)
            add(" ")
        }
    }

    fun dictionaryMatchesVocabulary(dictionary: List<String>, vocabularySize: Int): Boolean =
        vocabularySize > 1 && dictionary.size == vocabularySize

    /**
     * Reads batch support from the exported ONNX input contract. Batch=1 is deliberately treated
     * as serial compatibility mode. A negative/zero batch dimension is dynamic. For fixed batch
     * exports, the last bucket is padded by repeating its final crop and excess outputs are ignored.
     */
    fun batchPlan(widths: List<Int>, inputShape: LongArray, maxBatchRows: Int = MAX_BATCH_ROWS): List<Batch> {
        if (widths.isEmpty() || inputShape.isEmpty() || maxBatchRows < 1) return emptyList()
        val declaredBatch = inputShape[0]
        val dynamicBatch = declaredBatch <= 0L
        val capacity = when {
            dynamicBatch -> maxBatchRows
            declaredBatch == 1L -> 1
            declaredBatch in 2L..maxBatchRows.toLong() -> declaredBatch.toInt()
            else -> return widths.mapIndexed { index, width -> Batch(width, listOf(index), 1) }
        }
        val result = ArrayList<Batch>()
        widths.indices.groupBy { widths[it] }.toSortedMap().forEach { (width, indices) ->
            var start = 0
            while (start < indices.size) {
                val actual = indices.subList(start, min(start + capacity, indices.size))
                val tensorRows = if (dynamicBatch) actual.size else capacity
                result += Batch(width, actual.toList(), tensorRows)
                start += actual.size
            }
        }
        return result
    }

    fun ctcGreedyDecode(
        logits: FloatArray,
        offset: Int,
        steps: Int,
        vocabularySize: Int,
        dictionary: List<String>,
    ): String? {
        if (!dictionaryMatchesVocabulary(dictionary, vocabularySize) || steps < 0 || offset < 0) return null
        val required = offset.toLong() + steps.toLong() * vocabularySize.toLong()
        if (required > logits.size) return null
        val output = StringBuilder(steps)
        var previous = 0
        for (step in 0 until steps) {
            val base = offset + step * vocabularySize
            var bestIndex = 0
            var bestValue = Float.NEGATIVE_INFINITY
            for (classIndex in 0 until vocabularySize) {
                val value = logits[base + classIndex]
                if (value > bestValue) {
                    bestValue = value
                    bestIndex = classIndex
                }
            }
            if (bestIndex != 0 && bestIndex != previous) output.append(dictionary[bestIndex])
            previous = bestIndex
        }
        return output.toString().trim()
    }

    fun ctcGreedyDecode(
        logits: java.nio.FloatBuffer,
        offset: Int,
        steps: Int,
        vocabularySize: Int,
        dictionary: List<String>,
    ): String? {
        if (!dictionaryMatchesVocabulary(dictionary, vocabularySize) || steps < 0 || offset < 0) return null
        val required = offset.toLong() + steps.toLong() * vocabularySize.toLong()
        if (required > logits.limit()) return null
        val output = StringBuilder(steps)
        var previous = 0
        for (step in 0 until steps) {
            val base = offset + step * vocabularySize
            var bestIndex = 0
            var bestValue = Float.NEGATIVE_INFINITY
            for (classIndex in 0 until vocabularySize) {
                val value = logits.get(base + classIndex)
                if (value > bestValue) {
                    bestValue = value
                    bestIndex = classIndex
                }
            }
            if (bestIndex != 0 && bestIndex != previous) output.append(dictionary[bestIndex])
            previous = bestIndex
        }
        return output.toString().trim()
    }
}
