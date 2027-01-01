package dev.shell.photoeditor.models

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class FontGptPoint(val x: Double, val y: Double)
internal data class FontGptReferenceGlyph(
    val character: Char,
    val contours: List<List<FontGptPoint>>,
    val advance: Double,
)
internal data class FontGptDecodedGlyph(
    val contours: List<List<FontGptPoint>>,
    val advance: Double,
    val ended: Boolean,
    val stoppedAtAdvance: Boolean,
    val truncated: Boolean,
    val generatedTokens: Int,
)

/**
 * Scribe/pen-hop codec ported from the upstream FontGPT v2.6 tokenizer.
 * Token ranges and BPE merges are read from the metadata emitted beside the
 * exact ONNX checkpoint; they are never duplicated as guessed constants.
 */
internal class FontGptScribeCodec(metadataJson: String) {
    private val root = JSONObject(metadataJson)
    private val config = root.getJSONObject("model_config")
    private val app = root.getJSONObject("app_runtime")
    private val special = root.getJSONObject("special_tokens")
    private val grid = app.getDouble("grid")
    private val pointQuantizationUnit = app.getDouble("point_quantization_unit")
    private val hop0 = app.getInt("hop0")
    private val vocab = config.getInt("vocab_size")
    private val blockSize = config.getInt("block_size")
    private val hopX = app.getJSONArray("hop_x")
    private val hopY = app.getJSONArray("hop_y")
    private val xMin = hopX.getInt(0)
    private val xMax = hopX.getInt(1)
    private val yMin = hopY.getInt(0)
    private val yMax = hopY.getInt(1)
    private val xCount = xMax - xMin + 1
    private val yCount = yMax - yMin + 1
    private val down = special.getInt("down")
    private val up = special.getInt("up")
    private val pad = special.getInt("pad")
    private val end = special.getInt("end")
    private val word = special.getInt("word")
    private val bos = special.getInt("bos")
    private val directions = Array(8) { index ->
        val item = app.getJSONArray("directions").getJSONArray(index)
        intArrayOf(item.getInt(0), item.getInt(1))
    }
    private val merges = buildList {
        val array = root.getJSONArray("walk_merges")
        for (index in 0 until array.length()) {
            val item = array.getJSONArray(index)
            add(Triple(item.getInt(0), item.getInt(1), item.getInt(2)))
        }
    }
    private val inverse = merges.associate { it.third to (it.first to it.second) }

    init {
        require(root.optString("model") == "FontGPT v2.6") {
            "FONTGPT_METADATA_MODEL_MISMATCH"
        }
        require(app.optInt("schema_version") == 1 &&
            app.optString("tokenizer") == "scribe" &&
            app.optBoolean("pen_hop")
        ) { "FONTGPT_RUNTIME_METADATA_UNSUPPORTED" }
        require(kotlin.math.abs(grid - 1.0 / 128.0) < 1e-12) {
            "FONTGPT_GRID_INVALID"
        }
        require(pointQuantizationUnit.isFinite() &&
            pointQuantizationUnit in 1e-6..0.1
        ) { "FONTGPT_POINT_QUANTIZATION_UNIT_INVALID" }
        require(xMin == -192 && xMax == 447 && yMin == -320 && yMax == 223) {
            "FONTGPT_HOP_RANGE_INVALID"
        }
        require(hop0 == 522 && vocab == 1710 && blockSize == 2560) {
            "FONTGPT_MODEL_SHAPE_UNSUPPORTED"
        }
        require(merges.size == 512) { "FONTGPT_MERGE_COUNT_INVALID: ${merges.size}" }
        require(down == 8 && up == 9 && pad == 1706 && end == 1707 &&
            word == 1708 && bos == 1709
        ) { "FONTGPT_SPECIAL_TOKEN_IDS_INVALID" }
        merges.forEachIndexed { index, merge ->
            require(
                merge.third == 10 + index &&
                    merge.first in 0 until merge.third &&
                    merge.second in 0 until merge.third
            ) { "FONTGPT_BPE_MERGE_INVALID: index=$index" }
        }
    }

    private data class Cell(val x: Int, val y: Int)

    fun buildPrefix(references: List<FontGptReferenceGlyph>): LongArray {
        require(references.size == 4) { "FONTGPT_REQUIRES_FOUR_REFERENCE_GLYPHS" }
        require(references.map { it.character }.distinct().size == 4) {
            "FONTGPT_REFERENCE_CHARACTERS_NOT_DISTINCT"
        }
        val tokens = ArrayList<Int>()
        tokens += bos
        for (reference in references) {
            val glyphTokens = encodeGlyph(reference)
            require(glyphTokens.isNotEmpty()) {
                "FONTGPT_REFERENCE_ENCODING_EMPTY: ${reference.character}"
            }
            tokens.addAll(glyphTokens)
            tokens += word
            tokens += word
        }
        require(tokens.size < blockSize - 16) {
            "FONTGPT_PREFIX_EXCEEDS_CONTEXT: ${tokens.size}/$blockSize"
        }
        return tokens.map(Int::toLong).toLongArray()
    }

    fun buildTextContext(references: List<FontGptReferenceGlyph>, target: Char): LongArray {
        require(references.size == 4) { "FONTGPT_TEXT_CONTEXT_REQUIRES_FOUR_REFERENCES" }
        require(target.code in 0x21..0x7e) { "FONTGPT_TARGET_NOT_PRINTABLE_ASCII" }
        val text = (references.map { it.character } + target).joinToString(" ")
        val bytes = text.toByteArray(Charsets.UTF_8)
        val result = LongArray(65)
        for (index in 0 until min(bytes.size, 64)) {
            result[index] = (bytes[index].toInt() and 0xff).toLong() + 1L
        }
        result[min(bytes.size, 64)] = 257L
        return result
    }

    /**
     * Equivalent to ScribeTokenizer.encode_word() with raster and plan disabled:
     * grid-quantize points; encode each stroke as HOP-X/HOP-Y, residual moves,
     * DOWN, direction walk, UP; then apply the checkpoint's ordered 512 BPE merges.
     */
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
            if (points.size > 1 && squaredDistance(points.first(), points.last()) > grid * grid * 0.25) {
                points += points.first()
            }
            require(points.isNotEmpty()) { "FONTGPT_REFERENCE_STROKE_EMPTY" }
            val cells = points.map {
                val quantizedX = Math.rint(it.x / pointQuantizationUnit) * pointQuantizationUnit
                val quantizedY = Math.rint(it.y / pointQuantizationUnit) * pointQuantizationUnit
                Cell(Math.rint(quantizedX / grid).toInt(), Math.rint(quantizedY / grid).toInt())
            }
            appendHop(base, cells.first())
            base += down
            for (index in 1 until cells.size) {
                appendDirectionWalk(base, cells[index - 1], cells[index])
            }
            base += up
        }
        return applyMerges(base)
    }

    private fun squaredDistance(a: FontGptPoint, b: FontGptPoint): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return dx * dx + dy * dy
    }

    private fun appendHop(out: MutableList<Int>, cell: Cell) {
        val clippedX = cell.x.coerceIn(xMin, xMax)
        val clippedY = cell.y.coerceIn(yMin, yMax)
        out += hop0 + clippedX - xMin
        out += hop0 + xCount + clippedY - yMin

        val dx = cell.x - clippedX
        val dy = cell.y - clippedY
        val diagonal = min(abs(dx), abs(dy))
        repeat(diagonal) { out += directionIndex(dx.sign(), dy.sign()) }
        repeat(max(abs(dx), abs(dy)) - diagonal) {
            out += if (abs(dx) > abs(dy)) directionIndex(dx.sign(), 0)
                else directionIndex(0, dy.sign())
        }
    }

    private fun Int.sign(): Int = when {
        this < 0 -> -1
        this > 0 -> 1
        else -> 0
    }

    private fun directionIndex(dx: Int, dy: Int): Int {
        val index = directions.indexOfFirst { it[0] == dx && it[1] == dy }
        require(index >= 0) { "FONTGPT_DIRECTION_NOT_IN_VOCABULARY: $dx,$dy" }
        return index
    }

    private fun appendDirectionWalk(out: MutableList<Int>, from: Cell, to: Cell) {
        val dx = to.x - from.x
        val dy = to.y - from.y
        val long = max(abs(dx), abs(dy))
        if (long == 0) return
        val short = min(abs(dx), abs(dy))
        fun minor(step: Int): Int = -Math.floorDiv(long - 2 * step * short, 2 * long)
        for (step in 0 until long) {
            val minorStep = minor(step + 1) - minor(step)
            val ux = dx.sign() * if (abs(dx) == long) 1 else minorStep
            val uy = dy.sign() * if (abs(dy) == long) 1 else minorStep
            out += directionIndex(ux, uy)
        }
    }

    private fun applyMerges(source: List<Int>): List<Int> {
        var tokens = source
        for ((left, right, merged) in merges) {
            if (tokens.size < 2) break
            val next = ArrayList<Int>(tokens.size)
            var index = 0
            while (index < tokens.size) {
                if (index + 1 < tokens.size &&
                    tokens[index] == left &&
                    tokens[index + 1] == right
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

    private fun expand(tokens: List<Long>): List<Int> {
        var expanded = tokens
            .filter { it >= 0L && it < vocab.toLong() }
            .filter { it < pad.toLong() }
            .map(Long::toInt)
        // Merge IDs are assigned in topological order: a parent ID is greater
        // than either child. Descending expansion therefore restores base walks.
        for ((merged, pair) in inverse.entries.sortedByDescending { it.key }) {
            if (merged !in expanded) continue
            val next = ArrayList<Int>(expanded.size + 8)
            expanded.forEach { token ->
                if (token == merged) {
                    next += pair.first
                    next += pair.second
                } else {
                    next += token
                }
            }
            expanded = next
        }
        return expanded
    }

    private data class PenPoint(val x: Double, val y: Double, val down: Boolean)
    private data class Stroke(val points: List<PenPoint>)

    private fun decodePenPoints(tokens: List<Long>): List<PenPoint> {
        val expanded = expand(tokens)
        var x = 0
        var y = 0
        var penDown = false
        val output = ArrayList<PenPoint>()
        for (token in expanded) {
            when {
                token in hop0 until hop0 + xCount -> x = token - hop0 + xMin
                token in hop0 + xCount until hop0 + xCount + yCount ->
                    y = token - hop0 - xCount + yMin
                token == down -> {
                    penDown = true
                    output += PenPoint(x * grid, y * grid, true)
                }
                token == up -> {
                    if (penDown) output += PenPoint(x * grid, y * grid, false)
                    penDown = false
                }
                token in 0..7 -> {
                    x += directions[token][0]
                    y += directions[token][1]
                    if (penDown) output += PenPoint(x * grid, y * grid, true)
                }
            }
        }
        return smooth3(output)
    }

    private fun splitStrokes(points: List<PenPoint>): List<Stroke> {
        val strokes = ArrayList<Stroke>()
        var current = ArrayList<PenPoint>()
        for (point in points) {
            if (point.down) {
                current += point
            } else {
                if (current.isNotEmpty()) {
                    strokes += Stroke(current.toList())
                    current = ArrayList()
                }
            }
        }
        if (current.isNotEmpty()) strokes += Stroke(current.toList())
        return strokes
    }

    private fun smooth3(points: List<PenPoint>): List<PenPoint> {
        val output = points.toMutableList()
        var start = 0
        while (start < output.size) {
            if (!output[start].down) {
                start++
                continue
            }
            var end = start
            while (end + 1 < output.size && output[end + 1].down) end++
            if (end - start >= 2) {
                val original = output.subList(start, end + 1).toList()
                for (index in start + 1 until end) {
                    val local = index - start
                    output[index] = PenPoint(
                        (original[local - 1].x + original[local].x + original[local + 1].x) / 3.0,
                        (original[local - 1].y + original[local].y + original[local + 1].y) / 3.0,
                        true,
                    )
                }
            }
            start = end + 1
        }
        return output
    }

    fun decodeGenerated(
        generatedTokens: List<Long>,
        ended: Boolean,
        stoppedAtAdvance: Boolean,
    ): FontGptDecodedGlyph {
        val points = decodePenPoints(generatedTokens)
        val strokes = splitStrokes(points)
        val hasAdvance = strokes.lastOrNull()?.points?.size == 1
        val advance = if (hasAdvance) {
            strokes.last().points.single().x
        } else {
            val maxX = strokes.filter { it.points.size >= 3 }
                .flatMap { it.points }
                .maxOfOrNull { it.x } ?: 0.0
            max(maxX + 0.05, 0.1)
        }
        var contours = strokes
            .filter { it.points.size >= 3 }
            .map { it.points.map { point -> FontGptPoint(point.x, point.y) } }

        val truncated = !ended && !stoppedAtAdvance
        if (truncated) {
            val lastClosed = contours.indexOfLast { contour ->
                squaredDistance(contour.first(), contour.last()) <= (1.0 / 64.0) * (1.0 / 64.0)
            }
            contours = if (lastClosed >= 0) contours.take(lastClosed + 1) else emptyList()
        }

        // A glyph is always a candidate only when at least one complete contour
        // survived the upstream stop/salvage rules.
        return FontGptDecodedGlyph(
            contours = contours,
            advance = advance,
            ended = ended,
            stoppedAtAdvance = stoppedAtAdvance,
            truncated = truncated,
            generatedTokens = generatedTokens.size,
        )
    }

    fun generate(
        runtime: FontGptOnnxRuntime,
        references: List<FontGptReferenceGlyph>,
        target: Char,
        maxNewTokens: Int = 900,
    ): FontGptDecodedGlyph {
        val prefix = buildPrefix(references).toMutableList()
        val context = buildTextContext(references, target)
        val budget = min(maxNewTokens, (blockSize - 2 - prefix.size).coerceAtLeast(0))
        require(budget >= 16) { "FONTGPT_GENERATION_BUDGET_TOO_SMALL: $budget" }

        val generated = ArrayList<Long>(budget)
        var ended = false
        var advanceStop = false
        // The reference prefix ends with WORD; upstream hop_state therefore starts at 0.
        var hopState = 0
        var previousToken = prefix.lastOrNull()?.toInt() ?: word
        for (step in 0 until budget) {
            val logits = runtime.nextTokenLogits(prefix.toLongArray(), context)
            require(logits.size == vocab) { "FONTGPT_LOGIT_SIZE_INVALID" }
            var best = -1
            var bestValue = Float.NEGATIVE_INFINITY
            for (index in logits.indices) {
                val allowed = when (hopState) {
                    0 -> index in hop0 until hop0 + xCount || index == end || index == word
                    1 -> index in hop0 + xCount until hop0 + xCount + yCount
                    2 -> (index < hop0 && index != down && index != up) || index == down
                    3 -> (index < hop0 && index != down && index != up) || index == up
                    else -> false
                }
                val value = logits[index]
                if (allowed && value.isFinite() && value > bestValue) {
                    bestValue = value
                    best = index
                }
            }
            require(best >= 0) { "FONTGPT_NO_VALID_HOP_GRAMMAR_TOKEN: state=$hopState" }
            generated += best.toLong()
            prefix += best.toLong()

            when {
                best == end || best == word -> {
                    ended = true
                    break
                }
                best == up || best >= vocab - 2 -> hopState = 0
                best in hop0 until hop0 + xCount -> hopState = 1
                best in hop0 + xCount until hop0 + xCount + yCount -> hopState = 2
                best == down -> hopState = 3
            }
            // FONTEVAL_WALK_DOTSTOP=1: a one-point stroke (DOWN, UP) is the
            // advance marker. The upstream sampler then permits only END/WORD.
            if (previousToken == down && best == up) {
                advanceStop = true
                break
            }
            previousToken = best
        }

        val decoded = decodeGenerated(generated, ended, advanceStop)
        require(decoded.contours.isNotEmpty()) {
            "FONTGPT_GENERATION_HAS_NO_COMPLETE_CONTOUR: tokens=${generated.size}; " +
                "ended=$ended; advanceStop=$advanceStop"
        }
        require(decoded.contours.all { contour -> contour.size >= 3 }) {
            "FONTGPT_GENERATED_CONTOUR_INVALID"
        }
        return decoded
    }
}
