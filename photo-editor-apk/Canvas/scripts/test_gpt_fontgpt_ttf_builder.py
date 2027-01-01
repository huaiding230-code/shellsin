import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

from fontTools.ttLib import TTFont

ROOT = Path(__file__).resolve().parent
SCRIPT = ROOT / "gpt_fontgpt_ttf_builder.py"
SPEC = importlib.util.spec_from_file_location("gpt_fontgpt_ttf_builder", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class FontGptCandidateFontTest(unittest.TestCase):
    def test_writes_true_type_candidate_with_counter_and_advance(self):
        spec = {
            "character": "8",
            "advance": 0.62,
            "contours": [
                [[0.08, -0.65], [0.52, -0.65], [0.52, 0.0], [0.08, 0.0]],
                [[0.20, -0.52], [0.20, -0.16], [0.40, -0.16], [0.40, -0.52]],
            ],
        }
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp) / "fontgpt-8.ttf"
            MODULE.write_ttf(json.dumps(spec), str(output))
            self.assertTrue(output.is_file())
            self.assertGreater(output.stat().st_size, 0)
            font = TTFont(str(output))
            try:
                glyph_name = font.getBestCmap()[ord("8")]
                coordinates, contour_ends, flags = font["glyf"][glyph_name].getCoordinates(font["glyf"])
                self.assertGreaterEqual(len(coordinates), 8)
                self.assertEqual(2, len(contour_ends))
                advance, left_side_bearing = font["hmtx"][glyph_name]
                self.assertEqual(620, advance)
                self.assertLessEqual(left_side_bearing, 80)
            finally:
                font.close()


if __name__ == "__main__":
    unittest.main()
