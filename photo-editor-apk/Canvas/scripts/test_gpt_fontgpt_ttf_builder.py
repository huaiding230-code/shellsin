import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

from fontTools.ttLib import TTFont

ROOT = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location(
    "gpt_fontgpt_ttf_builder", ROOT / "gpt_fontgpt_ttf_builder.py"
)
BUILDER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUILDER)


class FontGptCandidateTtfTest(unittest.TestCase):
    def _build(self, data):
        temp = tempfile.TemporaryDirectory()
        output = Path(temp.name) / "fontgpt.ttf"
        BUILDER.write_ttf(json.dumps(data), str(output))
        font = TTFont(str(output))
        return temp, font

    def test_emits_single_glyph_ttf_with_hole_and_advance(self):
        data = {
            "character": "8",
            "advance": 0.62,
            "contours": [
                [[0.08, -0.65], [0.52, -0.65], [0.52, 0.0], [0.08, 0.0]],
                [[0.20, -0.52], [0.20, -0.16], [0.40, -0.16], [0.40, -0.52]],
            ],
        }
        temp, font = self._build(data)
        try:
            glyph_name = font.getBestCmap()[ord("8")]
            coordinates, ends, flags = font["glyf"][glyph_name].getCoordinates(font["glyf"])
            self.assertEqual(8, len(coordinates))
            self.assertEqual(2, len(ends))
            self.assertEqual(620, font["hmtx"][glyph_name][0])
        finally:
            font.close()
            temp.cleanup()

    def test_sampled_lower_bowl_is_written_as_true_quadratic_curves(self):
        # The top and shoulder are deliberate corners; the lower bowl is a
        # sampled arc that must become smooth quadratic segments, not lineTo steps.
        outline = [
            [0.08, -0.00], [0.68, -0.00], [0.68, -0.14], [0.24, -0.14],
            [0.23, -0.34], [0.39, -0.34], [0.48, -0.36], [0.56, -0.41],
            [0.62, -0.48], [0.65, -0.57], [0.65, -0.67], [0.62, -0.76],
            [0.56, -0.83], [0.48, -0.87], [0.39, -0.88], [0.29, -0.87],
            [0.21, -0.83], [0.15, -0.77], [0.11, -0.69], [0.23, -0.64],
            [0.26, -0.70], [0.31, -0.74], [0.39, -0.75], [0.46, -0.73],
            [0.50, -0.68], [0.51, -0.61], [0.49, -0.54], [0.44, -0.50],
            [0.36, -0.49], [0.11, -0.49],
        ]
        temp, font = self._build({"character": "5", "advance": 0.75, "contours": [outline]})
        try:
            glyph_name = font.getBestCmap()[ord("5")]
            glyph = font["glyf"][glyph_name]
            coordinates, ends, flags = glyph.getCoordinates(font["glyf"])
            off_curve_count = sum(1 for flag in flags if (flag & 1) == 0)
            self.assertGreaterEqual(off_curve_count, 12)
            self.assertEqual((80, 0, 680, 880), (glyph.xMin, glyph.yMin, glyph.xMax, glyph.yMax))
        finally:
            font.close()
            temp.cleanup()

    def test_curve_segments_preserve_deliberate_square_terminals(self):
        outline = [
            [0.10, 0.00], [0.40, 0.00], [0.70, 0.00], [0.70, -0.12],
            [0.22, -0.12], [0.22, -0.27], [0.22, -0.42], [0.10, -0.42],
        ]
        temp, font = self._build({"character": "5", "advance": 0.8, "contours": [outline]})
        try:
            glyph_name = font.getBestCmap()[ord("5")]
            glyph = font["glyf"][glyph_name]
            coordinates, ends, flags = glyph.getCoordinates(font["glyf"])
            points = {(int(x), int(y)) for x, y in coordinates}
            self.assertIn((100, 0), points)
            self.assertIn((700, 0), points)
            self.assertIn((220, 120), points)
            self.assertIn((220, 420), points)
        finally:
            font.close()
            temp.cleanup()


if __name__ == "__main__":
    unittest.main(verbosity=2)
