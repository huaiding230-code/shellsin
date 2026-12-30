#!/usr/bin/env python3
"""Build a compact, licensed ASCII font bundle for the GPT 0.4.4 renderer."""
from __future__ import annotations

import json
import sys
import tempfile
import zipfile
from pathlib import Path

from fontTools.ttLib import TTFont
from fontTools.subset import Options, Subsetter

FONT_SOURCES = {
    "liberation_narrow.ttf": Path("/usr/share/fonts/truetype/liberation/LiberationSansNarrow-Regular.ttf"),
    "noto_extra_condensed.ttf": Path("/usr/share/fonts/truetype/noto/NotoSans-ExtraCondensedLight.ttf"),
    "roboto_condensed.ttf": Path("/usr/share/fonts/truetype/roboto/unhinted/RobotoCondensed-Light.ttf"),
    "nimbus_narrow.otf": Path("/usr/share/fonts/opentype/urw-base35/NimbusSansNarrow-Regular.otf"),
    "noto_semicondensed.ttf": Path("/usr/share/fonts/truetype/noto/NotoSans-SemiCondensedExtraLight.ttf"),
}
LICENSE_SOURCES = {
    "LICENSE-Liberation.txt": Path("/usr/share/doc/fonts-liberation-sans-narrow/copyright"),
    "LICENSE-Noto.txt": Path("/usr/share/doc/fonts-noto-core/copyright"),
    "LICENSE-Roboto.txt": Path("/usr/share/doc/fonts-roboto-unhinted/copyright"),
    "LICENSE-URW-Base35.txt": Path("/usr/share/doc/fonts-urw-base35/copyright"),
}
ASCII = "".join(chr(code) for code in range(32, 127))
SUPPORTED_CHARS = ASCII[1:]

def subset_font(source: Path, target: Path) -> None:
    font = TTFont(str(source), recalcBBoxes=False, recalcTimestamp=False)
    options = Options()
    options.layout_features = ["*"]
    options.name_IDs = [0, 1, 2, 3, 4, 5, 6]
    options.name_legacy = True
    options.name_languages = [0x409]
    options.notdef_glyph = True
    options.notdef_outline = True
    options.recommended_glyphs = True
    subsetter = Subsetter(options=options)
    subsetter.populate(text=ASCII)
    subsetter.subset(font)
    font.save(str(target), reorderTables=False)

def main() -> None:
    output = Path(sys.argv[1])
    output.parent.mkdir(parents=True, exist_ok=True)
    for path in (*FONT_SOURCES.values(), *LICENSE_SOURCES.values()):
        if not path.is_file():
            raise SystemExit(f"GPT_FONT_BUNDLE_INPUT_MISSING: {path}")
    with tempfile.TemporaryDirectory(prefix="gpt-v044-fonts-") as tmp:
        root = Path(tmp)
        for name, source in FONT_SOURCES.items():
            subset_font(source, root / name)
        paths = {character: list(FONT_SOURCES.keys()) for character in SUPPORTED_CHARS}
        (root / "font_paths.json").write_text(
            json.dumps(paths, ensure_ascii=False, sort_keys=True), encoding="utf-8"
        )
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as bundle:
            for name in FONT_SOURCES:
                bundle.write(root / name, arcname=name)
            bundle.write(root / "font_paths.json", arcname="font_paths.json")
            for name, source in LICENSE_SOURCES.items():
                bundle.write(source, arcname=name)
    if not output.is_file() or output.stat().st_size <= 0:
        raise SystemExit("GPT_FONT_BUNDLE_OUTPUT_EMPTY")
    with zipfile.ZipFile(output) as bundle:
        names = set(bundle.namelist())
        if "font_paths.json" not in names or not set(FONT_SOURCES).issubset(names):
            raise SystemExit("GPT_FONT_BUNDLE_SELF_CHECK_FAILED")
        if len(json.loads(bundle.read("font_paths.json"))) != len(SUPPORTED_CHARS):
            raise SystemExit("GPT_FONT_BUNDLE_DIGIT_MAP_SELF_CHECK_FAILED")
    print(f"GPT 0.4.4 font bundle: {output.stat().st_size} bytes")
    
if __name__ == "__main__":
    main()
