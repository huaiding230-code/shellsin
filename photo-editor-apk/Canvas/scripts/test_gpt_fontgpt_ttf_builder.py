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
    def test_emits_single_glyph_ttf_with_hole_and_advance(self):
        data = {
            "character": "8",
            "advance": 0.62,
            "contours": [
                [[0.08, -0.65], [0.52, -0.65], [0.52, 0.0], [0.08, 0.0]],
                [[0.20, -0.52], [0.20, -0.16], [0.40, -0.16], [0.40, -0.52]],
            ],
        }
        with tempfile.TemporaryDirectory() as temp:
            output = Path(temp) / "fontgpt-8.ttf"
            BUILDER.write_ttf(json.dumps(data), str(output))
            self.assertTrue(output.is_file())
            self.assertGreater(output.stat().st_size, 0)
            font = TTFont(str(output))
            try:
                glyph_name = font.getBestCmap()[ord("8")]
                coordinates, ends, flags = font["glyf"][glyph_name].getCoordinates(font["glyf"])
                self.assertGreater(len(coordinates), 8)
                self.assertEqual(2, len(ends))
                self.assertEqual(620, font["hmtx"][glyph_name][0])
            finally:
                font.close()


if __name__ == "__main__":
    unittest.main()
