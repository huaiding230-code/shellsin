package dev.shell.photoeditor.models

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class FontGptScribeCodecTest {
    private val metadata: String by lazy {
        javaClass.getResourceAsStream("/fontgpt_v2.6_test_metadata.json")!!
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    }

    @Test
    fun scribeRectangleEncodingMatchesOfficialTokenizerVector() {
        val codec = FontGptScribeCodec(metadata)
        val reference = FontGptReferenceGlyph(
            character = '5',
            contours = listOf(
                listOf(
                    FontGptPoint(0.05, -0.60),
                    FontGptPoint(0.45, -0.60),
                    FontGptPoint(0.45, 0.0),
                    FontGptPoint(0.05, 0.0),
                    FontGptPoint(0.05, -0.60),
                ),
            ),
            advance = 0.60,
        )
        val expected = longArrayOf(
            720, 1405, 8, 431, 16, 174, 317, 502, 17,
            199, 96, 6, 9, 791, 1482, 8, 9,
        )
        assertArrayEquals(expected, codec.encodeGlyph(reference).map(Int::toLong).toLongArray())
    }

    @Test
    fun scribeCounterEncodingMatchesOfficialTokenizerVector() {
        val codec = FontGptScribeCodec(metadata)
        val reference = FontGptReferenceGlyph(
            character = '8',
            contours = listOf(
                listOf(
                    FontGptPoint(0.02, -0.62),
                    FontGptPoint(0.48, -0.62),
                    FontGptPoint(0.48, 0.0),
                    FontGptPoint(0.02, 0.0),
                    FontGptPoint(0.02, -0.62),
                ),
                listOf(
                    FontGptPoint(0.14, -0.48),
                    FontGptPoint(0.14, -0.14),
                    FontGptPoint(0.36, -0.14),
                    FontGptPoint(0.36, -0.48),
                    FontGptPoint(0.14, -0.48),
                ),
            ),
            advance = 0.60,
        )
        val expected = longArrayOf(
            717, 1403, 8, 79, 197, 12, 174, 92, 87, 502, 290, 199, 493, 9,
            732, 1421, 8, 68, 347, 237, 72, 362, 354, 9,
            791, 1482, 8, 9,
        )
        assertArrayEquals(expected, codec.encodeGlyph(reference).map(Int::toLong).toLongArray())
    }

    @Test
    fun textContextUsesOfficialUtf8PlusOneByteEncoding() {
        val codec = FontGptScribeCodec(metadata)
        val refs = listOf('H', 'o', 'a', 'g').map { char ->
            FontGptReferenceGlyph(char, listOf(listOf(
                FontGptPoint(0.1, -0.6),
                FontGptPoint(0.4, -0.6),
                FontGptPoint(0.4, 0.0),
                FontGptPoint(0.1, 0.0),
                FontGptPoint(0.1, -0.6),
            )), 0.6)
        }
        val actual = codec.buildTextContext(refs, '5')
        assertArrayEquals(
            longArrayOf(73, 33, 112, 33, 98, 33, 104, 33, 54, 257, 0, 0),
            actual.copyOf(12),
        )
        assertEquals(65, actual.size)
    }

    @Test
    fun decoderRestoresClosedContourAndAdvanceMarker() {
        val codec = FontGptScribeCodec(metadata)
        val generated = listOf(
            720L, 1405L, 8L, 431L, 16L, 174L, 317L, 502L, 17L,
            199L, 96L, 6L, 9L, 791L, 1482L, 8L, 9L,
        )
        val decoded = codec.decodeGenerated(
            generatedTokens = generated,
            ended = false,
            stoppedAtAdvance = true,
        )
        assertEquals(1, decoded.contours.size)
        assertTrue(decoded.contours.single().size >= 4)
        assertEquals(0.6015625, decoded.advance, 1e-9)
        assertTrue(decoded.stoppedAtAdvance)
        assertTrue(decoded.contours.single().first().x.isFinite())
    }
}
