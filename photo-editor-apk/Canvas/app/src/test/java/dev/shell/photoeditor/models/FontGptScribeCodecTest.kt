package dev.shell.photoeditor.models

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FontGptScribeCodecTest {
    private val fixture: JSONObject by lazy {
        val stream = javaClass.getResourceAsStream("/fontgpt_v2.6_codec_golden.json")
            ?: error("FONTGPT_CODEC_GOLDEN_FIXTURE_MISSING")
        stream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    }
    private val codec: FontGptScribeCodec by lazy {
        FontGptScribeCodec(fixture.getJSONObject("runtime_metadata").toString())
    }

    @Test
    fun officialRectangleAndCounterTokenizationMatchGoldenVectors() {
        val vectors = fixture.getJSONObject("codec_test_vectors")
        for ((name, character) in listOf("rectangle" to 'H', "counter" to 'o')) {
            val vector = vectors.getJSONObject(name)
            val reference = referenceFromOfficialPoints(vector, character)
            val actual = codec.encodeGlyph(reference)
            val expected = vector.getJSONArray("tokens").toLongList()
            assertEquals("official Scribe token vector: $name", expected, actual.map(Int::toLong))
        }
    }

    @Test
    fun officialDecoderRestoresContoursAndAdvance() {
        val vectors = fixture.getJSONObject("codec_test_vectors")
        for (name in listOf("rectangle", "counter")) {
            val vector = vectors.getJSONObject(name)
            val reference = referenceFromOfficialPoints(vector, if (name == "rectangle") 'H' else 'o')
            val tokens = vector.getJSONArray("tokens").toLongList()
            val decoded = codec.decodeGenerated(tokens, ended = true, stoppedAtAdvance = true)
            val expectedContours = contoursFromOfficialDecoded(vector.getJSONArray("decoded_smooth_points"))
            assertEquals("contour count: $name", expectedContours.size, decoded.contours.size)
            assertEquals(
                "advance: $name",
                officialAdvance(vector.getJSONArray("decoded_smooth_points")),
                decoded.advance,
                1e-9,
            )
            for (contourIndex in expectedContours.indices) {
                val expected = expectedContours[contourIndex]
                val actual = decoded.contours[contourIndex]
                assertEquals("point count: $name/$contourIndex", expected.size, actual.size)
                for (pointIndex in expected.indices) {
                    assertEquals(expected[pointIndex].x, actual[pointIndex].x, 1e-9)
                    assertEquals(expected[pointIndex].y, actual[pointIndex].y, 1e-9)
                }
            }
            assertTrue(decoded.ended)
            assertTrue(decoded.stoppedAtAdvance)
            assertTrue(!decoded.truncated)
        }
    }

    @Test
    fun byteTokenizerContextMatchesOfficialDataset() {
        val references = listOf('H', 'o', 'a', 'g').map {
            FontGptReferenceGlyph(it, emptyList(), 0.6)
        }
        val actual = codec.buildTextContext(references, '5')
        val expected = fixture.getJSONObject("text_context_test_vectors")
            .getJSONArray("H o a g 5").toLongList()
        assertEquals(expected, actual.toList())
    }

    private fun referenceFromOfficialPoints(
        vector: JSONObject,
        character: Char,
    ): FontGptReferenceGlyph {
        val contours = mutableListOf<List<FontGptPoint>>()
        var current = mutableListOf<FontGptPoint>()
        var advance: Double? = null
        val input = vector.getJSONArray("input_points")
        for (index in 0 until input.length()) {
            val row = input.getJSONArray(index)
            // Golden inputs are already on fonts.UNIT=0.0005 em. Small
            // sub-unit jitter must quantize away before the 1/128 grid step.
            val point = FontGptPoint(row.getDouble(0) + 0.0001, row.getDouble(1) - 0.0001)
            if (row.getDouble(2) >= 0.5) {
                current += point
            } else if (current.isNotEmpty()) {
                if (current.size == 1) advance = current.single().x
                else contours += current.toList()
                current = mutableListOf()
            }
        }
        if (current.isNotEmpty()) {
            if (current.size == 1) advance = current.single().x
            else contours += current.toList()
        }
        return FontGptReferenceGlyph(
            character = character,
            contours = contours,
            advance = advance ?: vector.getDouble("advance"),
        )
    }

    private fun officialAdvance(rows: org.json.JSONArray): Double {
        val strokes = mutableListOf<MutableList<FontGptPoint>>()
        var current = mutableListOf<FontGptPoint>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONArray(index)
            val point = FontGptPoint(row.getDouble(0), row.getDouble(1))
            if (row.getDouble(2) >= 0.5) {
                current += point
            } else if (current.isNotEmpty()) {
                strokes += current
                current = mutableListOf()
            }
        }
        if (current.isNotEmpty()) strokes += current
        return strokes.lastOrNull()?.singleOrNull()?.x
            ?: error("FONTGPT_OFFICIAL_ADVANCE_MARKER_MISSING")
    }

    private fun contoursFromOfficialDecoded(rows: org.json.JSONArray): List<List<FontGptPoint>> {
        val contours = mutableListOf<List<FontGptPoint>>()
        var current = mutableListOf<FontGptPoint>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONArray(index)
            val point = FontGptPoint(row.getDouble(0), row.getDouble(1))
            if (row.getDouble(2) >= 0.5) {
                current += point
            } else if (current.isNotEmpty()) {
                if (current.size >= 3) {
                    val points = if (samePoint(current.first(), current.last())) current.dropLast(1) else current
                    contours += points.toList()
                }
                current = mutableListOf()
            }
        }
        if (current.size >= 3) {
            val points = if (samePoint(current.first(), current.last())) current.dropLast(1) else current
            contours += points.toList()
        }
        return contours
    }

    private fun samePoint(a: FontGptPoint, b: FontGptPoint): Boolean =
        kotlin.math.abs(a.x - b.x) < 1e-9 && kotlin.math.abs(a.y - b.y) < 1e-9

    private fun org.json.JSONArray.toLongList(): List<Long> =
        (0 until length()).map { getLong(it) }
}
