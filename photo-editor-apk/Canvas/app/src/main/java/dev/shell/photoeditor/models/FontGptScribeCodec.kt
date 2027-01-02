package dev.shell.photoeditor.models

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class FontGptPoint(val x: Double, val y: Double)
internal data class FontGptReferenceGlyph(val character: Char, val contours: List<List<FontGptPoint>>, val advance: Double)
internal data class FontGptDecodedGlyph(
    val contours: List<List<FontGptPoint>>,
    val advance: Double,
    val ended: Boolean,
    val stoppedAtAdvance: Boolean,
    val truncated: Boolean,
    val generatedTokens: Int,
)

/** FontGPT v2.6 Scribe / pen-hop codec ported from the upstream tokenizer. */
internal class FontGptScribeCodec(metadataJson: String) {
    private val root = JSONObject(metadataJson)
    private val config = root.getJSONObject("model_config")
    private val app = root.getJSONObject("app_runtime")
    private val special = root.getJSONObject("special_tokens")
    private val grid = app.getDouble("grid")
    private val pointQuantizationUnit = app.getDouble("point_quantization_unit")
    private val hop0 = app.getInt("hop0")
    private val vocabSize = config.getInt("vocab_size")
    private val contextBlockSize = config.getInt("block_size")
    private val xRange = app.getJSONArray("hop_x")
    private val yRange = app.getJSONArray("hop_y")
    private val xMin = xRange.getInt(0)
    private val xMax = xRange.getInt(1)
    private val yMin = yRange.getInt(0)
    private val yMax = yRange.getInt(1)
    private val xCount = xMax - xMin + 1
    private val yCount = yMax - yMin + 1
    private val down = special.getInt("down")
    private val up = special.getInt("up")
    private val pad = special.getInt("pad")
    private val end = special.getInt("end")
    private val word = special.getInt("word")
    private val bos = special.getInt("bos")
    private val directions = Array(8) { index ->
        val pair = app.getJSONArray("directions").getJSONArray(index)
        intArrayOf(pair.getInt(0), pair.getInt(1))
    }
    private val merges = buildList {
        val array = root.getJSONArray("walk_merges")
        for (index in 0 until array.length()) {
            val pair = array.getJSONArray(index)
            add(Triple(pair.getInt(0), pair.getInt(1), pair.getInt(2)))
        }
    }
    private val inverseMerges = merges.associate { it.third to (it.first to it.second) }

    init {
        require(root.optString("model") == "FontGPT v2.6") { "FONTGPT_METADATA_MODEL_MISMATCH" }
        require(app.optInt("schema_version") == 1 &&
            app.optString("tokenizer") == "scribe" &&
            app.optBoolean("pen_hop")
        ) { "FONTGPT_SCRIBE_RUNTIME_METADATA_UNSUPPORTED" }
        require(kotlin.math.abs(grid - 1.0 / 128.0) < 1e-12) { "FONTGPT_GRID_INVALID" }
        require(kotlin.math.abs(pointQuantizationUnit - 0.0005) < 1e-12) {
            "FONTGPT_POINT_QUANTIZATION_UNIT_INVALID"
        }
        require(hop0 == 522 && vocabSize == 1710 && contextBlockSize == 2560) {
            "FONTGPT_MODEL_CONFIG_UNSUPPORTED"
        }
        require(xMin == -192 && xMax == 447 && yMin == -320 && yMax == 223) {
            "FONTGPT_HOP_COORDINATE_RANGES_INVALID"
        }
        require(down == 8 && up == 9 && pad == 1706 &&
            end == 1707 && word == 1708 && bos == 1709
        ) { "FONTGPT_SPECIAL_TOKEN_IDS_INVALID" }
        require(merges.size == 512) { "FONTGPT_BPE_MERGE_COUNT_INVALID" }
        merges.forEachIndexed { index, merge ->
            require(merge.third == 10 + index &&
                merge.first in 0 until merge.third &&
                merge.second in 0 until merge.third
            ) { "FONTGPT_BPE_MERGE_INVALID" }
        }
        require(app.getInt("text_context_length") == FontGptOnnxRuntime.TEXT_CONTEXT_LENGTH) {
            "FONTGPT_TEXT_CONTEXT_LENGTH_METADATA_MISMATCH"
        }
    }

    private data class Cell(val x: Int, val y: Int)
    private data class PenPoint(val x: Double, val y: Double, val down: Boolean)
    private data class Stroke(val points: List<PenPoint>)

    /** Upstream generate.py prefix: BOS + each reference glyph + WORD + WORD. */
    fun buildPrefix(references: List<FontGptReferenceGlyph>): LongArray {
        require(references.size == 4) { "FONTGPT_REQUIRES_FOUR_REFERENCE_GLYPHS" }
        require(references.map { it.character }.distinct().size == 4) {
            "FONTGPT_REFERENCE_CHARACTERS_NOT_DISTINCT"
        }
        val tokens = ArrayList<Int>()
        tokens += bos
        references.forEach { reference ->
            tokens.addAll(encodeGlyph(reference))
            tokens += word
            tokens += word
        }
        require(tokens.size < contextBlockSize - 16) { "FONTGPT_REFERENCE_PREFIX_TOO_LONG" }
        return tokens.map(Int::toLong).toLongArray()
    }

    /** ByteTokenizer: UTF-8 bytes + 1, end token 257, zero pad to 65. */
    fun buildTextContext(references: List<FontGptReferenceGlyph>, target: Char): LongArray {
        require(references.size == 4 && target.code in 0x21..0x7e) {
            "FONTGPT_TEXT_CONTEXT_INPUT_INVALID"
        }
        val text = (references.map { it.character } + target).joinToString(" ")
        val bytes = text.toByteArray(Charsets.UTF_8)
        val result = LongArray(FontGptOnnxRuntime.TEXT_CONTEXT_LENGTH)
        val count = min(bytes.size, 64)
        for (index in 0 until count) result[index] = (bytes[index].toInt() and 0xff).toLong() + 1L
        result[count] = 257L
        return result
    }

    /** ScribeTokenizer.encode_word(): base walk -> HOP tokens -> ordered BPE merges. */
    fun encodeGlyph(reference: FontGptReferenceGlyph): List<Int> {
        require(reference.advance.isFinite() && reference.advance > 0.0) {
            "FONTGPT_REFERENCE_ADVANCE_INVALID"
        }
        val paths = reference.contours.filter { it.size >= 3 }.toMutableList()
        require(paths.isNotEmpty()) { "FONTGPT_REFERENCE_CONTOURS_EMPTY" }
        paths += listOf(FontGptPoint(reference.advance, 0.0))
        val base = ArrayList<Int>()

        for (rawPath in paths) {
            val points = rawPath.toMutableList()
            if (points.size > 1 &&
                distanceSquared(points.first(), points.last()) > grid * grid * 0.25
            ) points += points.first()
            // Upstream generate.py first quantizes outline points to fonts.UNIT
            // (0.0005 em), then ScribeTokenizer.encode_bases rounds to 1/128 em.
            val cells = points.map {
                val quantizedX = Math.rint(it.x / pointQuantizationUnit) * pointQuantizationUnit
                val quantizedY = Math.rint(it.y / pointQuantizationUnit) * pointQuantizationUnit
                Cell(
                    Math.rint(quantizedX / grid).toInt(),
                    Math.rint(quantizedY / grid).toInt(),
                )
            }
            appendHop(base, cells.first())
            base += down
            for (index in 1 until cells.size) appendDirectionWalk(base, cells[index - 1], cells[index])
            base += up
        }
        return applyMerges(base)
    }

    private fun distanceSquared(a: FontGptPoint, b: FontGptPoint): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    private fun Int.signValue(): Int = when {
        this < 0 -> -1
        this > 0 -> 1
        else -> 0
    }

    private fun directionIndex(dx: Int, dy: Int): Int {
        val index = directions.indexOfFirst { it[0] == dx && it[1] == dy }
        require(index >= 0) { "FONTGPT_DIRECTION_INVALID" }
        return index
    }

    /** ScribeTokenizer.hopped(): clipped absolute HOP, diagonal residual, then straight. */
    private fun appendHop(output: MutableList<Int>, cell: Cell) {
        val clippedX = cell.x.coerceIn(xMin, xMax)
        val clippedY = cell.y.coerceIn(yMin, yMax)
        output += hop0 + clippedX - xMin
        output += hop0 + xCount + clippedY - yMin
        val dx = cell.x - clippedX
        val dy = cell.y - clippedY
        val diagonal = min(abs(dx), abs(dy))
        repeat(diagonal) { output += directionIndex(dx.signValue(), dy.signValue()) }
        repeat(max(abs(dx), abs(dy)) - diagonal) {
            output += if (abs(dx) > abs(dy)) directionIndex(dx.signValue(), 0)
                else directionIndex(0, dy.signValue())
        }
    }

    /** Same integer line walk as ScribeTokenizer.encode_bases(). */
    private fun appendDirectionWalk(output: MutableList<Int>, from: Cell, to: Cell) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val long = max(abs(dx), abs(dy))
        if (long == 0) return
        val short = min(abs(dx), abs(dy))
        fun minor(step: Int): Int = -Math.floorDiv(long - 2 * step * short, 2 * long)
        for (step in 0 until long) {
            val minorStep = minor(step + 1) - minor(step)
            val ux = dx.signValue() * if (abs(dx) == long) 1 else minorStep
            val uy = dy.signValue() * if (abs(dy) == long) 1 else minorStep
            output += directionIndex(ux, uy)
        }
    }

    /** Ordered left-to-right BPE passes from ScribeTokenizer.apply_merges(). */
    private fun applyMerges(source: List<Int>): List<Int> {
        var tokens = source
        for ((left, right, merged) in merges) {
            if (tokens.size < 2) break
            val next = ArrayList<Int>(tokens.size)
            var index = 0
            while (index < tokens.size) {
                if (index + 1 < tokens.size &&
                    tokens[index] == left && tokens[index + 1] == right
                ) {
                    next += merged
                    index += 2
                } else {
                    next += tokens[index]
                    index++
                }
            }
            tokens = next
        }
        return tokens
    }

    /** ScribeTokenizer.expand(): expand the acyclic merge tree by descending merge ID. */
    private fun expand(tokens: List<Long>): List<Int> {
        var expanded = tokens.filter { it >= 0L && it < pad.toLong() }.map(Long::toInt)
        for ((merged, pair) in inverseMerges.entries.sortedByDescending { it.key }) {
            if (merged !in expanded) continue
            val next = ArrayList<Int>(expanded.size + 8)
            expanded.forEach { token ->
                if (token == merged) {
                    next += pair.first
                    next += pair.second
                } else next += token
            }
            expanded = next
        }
        return expanded
    }

    /** ScribeTokenizer.decode_word() followed by its smooth3 decoder. */
    private fun decodePenPoints(tokens: List<Long>): List<PenPoint> {
        val expanded = expand(tokens)
        var x = 0
        var y = 0
        var penDown = false
        val points = ArrayList<PenPoint>()
        for (token in expanded) {
            when {
                token in hop0 until hop0 + xCount -> x = token - hop0 + xMin
                token in hop0 + xCount until hop0 + xCount + yCount ->
                    y = token - hop0 - xCount + yMin
                token == down -> {
                    penDown = true
                    points += PenPoint(x * grid, y * grid, true)
                }
                token == up -> {
                    if (penDown) points += PenPoint(x * grid, y * grid, false)
                    penDown = false
                }
                token in 0..7 -> {
                    x += directions[token][0]
                    y += directions[token][1]
                    if (penDown) points += PenPoint(x * grid, y * grid, true)
                }
            }
        }
        return smooth3(points)
    }

    /** Upstream _smooth_strokes(window=3): per-stroke moving average, endpoints kept. */
    private fun smooth3(points: List<PenPoint>): List<PenPoint> {
        val output = points.toMutableList()
        var start = 0
        while (start < output.size) {
            while (start < output.size && !output[start].down) start++
            if (start >= output.size) break
            var stop = start
            while (stop < output.size && output[stop].down) stop++
            if (stop - start >= 3) {
                val original = output.subList(start, stop).toList()
                for (index in start + 1 until stop - 1) {
                    val local = index - start
                    output[index] = PenPoint(
                        (original[local - 1].x + original[local].x + original[local + 1].x) / 3.0,
                        (original[local - 1].y + original[local].y + original[local + 1].y) / 3.0,
                        true,
                    )
                }
            }
            start = stop + 1
        }
        return output
    }

    private fun splitStrokes(points: List<PenPoint>): List<Stroke> {
        val strokes = ArrayList<Stroke>()
        var current = ArrayList<PenPoint>()
        for (point in points) {
            if (point.down) current += point
            else if (current.isNotEmpty()) {
                strokes += Stroke(current.toList())
                current = ArrayList()
            }
        }
        if (current.isNotEmpty()) strokes += Stroke(current.toList())
        return strokes
    }

    /** Stop/salvage behavior from generate.py: advance stroke or last closed contour. */
    fun decodeGenerated(
        generatedTokens: List<Long>,
        ended: Boolean,
        stoppedAtAdvance: Boolean,
    ): FontGptDecodedGlyph {
        val strokes = splitStrokes(decodePenPoints(generatedTokens))
        val advanceMarker = strokes.lastOrNull()?.takeIf { it.points.size == 1 }
        val truncated = !ended && !stoppedAtAdvance
        val retainedStrokes = if (!truncated) {
            strokes
        } else {
            val lastClosedIndex = strokes.indexOfLast { stroke ->
                stroke.points.size >= 3 &&
                    distanceSquared(
                        FontGptPoint(stroke.points.first().x, stroke.points.first().y),
                        FontGptPoint(stroke.points.last().x, stroke.points.last().y),
                    ) <= (1.0 / 64.0) * (1.0 / 64.0)
            }
            if (lastClosedIndex < 0) emptyList() else strokes.take(lastClosedIndex + 1)
        }

        val contours = retainedStrokes.filter { it.points.size >= 3 }.map { stroke ->
            val points = stroke.points.map { FontGptPoint(it.x, it.y) }
            if (points.size >= 2 && distanceSquared(points.first(), points.last()) <= 1e-12) {
                points.dropLast(1)
            } else points
        }.filter { it.size >= 3 }

        val maxX = contours.flatten().maxOfOrNull { it.x } ?: 0.0
        val advance = if (!truncated && advanceMarker != null) {
            advanceMarker.points.single().x
        } else max(maxX + 0.05, 0.1)

        return FontGptDecodedGlyph(
            contours, advance, ended, stoppedAtAdvance, truncated, generatedTokens.size
        )
    }

    /** Greedy autoregression constrained by the official PenTransformer.hop_mask(). */
    suspend fun generate(
        runtime: FontGptOnnxRuntime,
        references: List<FontGptReferenceGlyph>,
        target: Char,
        maxNewTokens: Int = 256,
        maxDurationMillis: Long = 20_000L,
    ): FontGptDecodedGlyph {
        require(maxNewTokens > 0 && maxDurationMillis > 0L) {
            "FONTGPT_GENERATION_LIMIT_INVALID"
        }
        val deadlineNanos = System.nanoTime() + maxDurationMillis * 1_000_000L
        val prefix = buildPrefix(references).toMutableList()
        val context = buildTextContext(references, target)
        val budget = min(maxNewTokens, (contextBlockSize - 2 - prefix.size).coerceAtLeast(0))
        require(budget >= 16) { "FONTGPT_GENERATION_BUDGET_TOO_SMALL" }

        var hopState = 0 // reference prefix ends in WORD
        var previousToken = prefix.last().toInt()
        var ended = false
        var stoppedAtAdvance = false
        val generated = ArrayList<Long>(budget)
        var cacheState: FontGptDecodeState? = null

        try {
            if (runtime.supportsKvCache) {
                cacheState = runtime.prefill(prefix.toLongArray(), context)
            }

            for (step in 0 until budget) {
                currentCoroutineContext().ensureActive()
                check(System.nanoTime() < deadlineNanos) {
                    "FONTGPT_GENERATION_TIME_BUDGET_EXCEEDED: max=${maxDurationMillis}ms; generated=${generated.size}"
                }
                val logits = cacheState?.logits
                    ?: runtime.nextTokenLogits(prefix.toLongArray(), context)
                currentCoroutineContext().ensureActive()
                require(logits.size == vocabSize) { "FONTGPT_LOGIT_SIZE_INVALID" }
            var bestToken = -1
            var bestLogit = Float.NEGATIVE_INFINITY

            for (token in logits.indices) {
                val allowed = when (hopState) {
                    0 -> token in hop0 until hop0 + xCount || token == end || token == word
                    1 -> token in hop0 + xCount until hop0 + xCount + yCount
                    2 -> (token < hop0 && token != down && token != up) || token == down
                    3 -> (token < hop0 && token != down && token != up) || token == up
                    else -> false
                }
                val value = logits[token]
                if (allowed && value.isFinite() && value > bestLogit) {
                    bestLogit = value
                    bestToken = token
                }
            }
            require(bestToken >= 0) { "FONTGPT_NO_VALID_HOP_GRAMMAR_TOKEN" }

                generated += bestToken.toLong()
                prefix += bestToken.toLong()
                when {
                    bestToken == end || bestToken == word -> {
                        ended = true
                        break
                    }
                    bestToken == up || bestToken >= vocabSize - 2 -> hopState = 0
                    bestToken in hop0 until hop0 + xCount -> hopState = 1
                    bestToken in hop0 + xCount until hop0 + xCount + yCount -> hopState = 2
                    bestToken == down -> hopState = 3
                }

                // FONTEVAL_WALK_DOTSTOP=1: DOWN,UP is the one-point advance marker.
                if (previousToken == down && bestToken == up) {
                    stoppedAtAdvance = true
                    break
                }
                previousToken = bestToken
                if (cacheState != null && step + 1 < budget) {
                    cacheState = runtime.decode(cacheState, bestToken.toLong())
                }
                yield()
            }
        } finally {
            cacheState?.close()
        }

        val decoded = decodeGenerated(generated, ended, stoppedAtAdvance)
        require(!decoded.truncated) {
            "FONTGPT_GENERATION_TOKEN_BUDGET_EXHAUSTED: generated=${generated.size}; budget=${budget}"
        }
        require(decoded.contours.isNotEmpty()) {
            "FONTGPT_GENERATION_HAS_NO_COMPLETE_CONTOUR"
        }
        require(decoded.advance.isFinite() && decoded.advance > 0.0) {
            "FONTGPT_GENERATED_ADVANCE_INVALID"
        }
        return decoded
    }
}
