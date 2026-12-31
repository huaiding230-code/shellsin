#!/usr/bin/env python3
"""Build a compact, licensed ASCII font bundle without changing CI font inventory."""
from __future__ import annotations
import json
import sys
import tempfile
import zipfile
from pathlib import Path
from fontTools.ttLib import TTFont
from fontTools.subset import Options, Subsetter

FONT_CANDIDATES = {
    "liberation_sans.ttf": ("LiberationSans-Regular.ttf",),
    "noto_sans.ttf": ("NotoSans-Regular.ttf",),
    "roboto_light.ttf": ("Roboto-Light.ttf",),
    "roboto_condensed.ttf": ("RobotoCondensed-Light.ttf", "Roboto-Regular.ttf"),
    "arimo.ttf": ("Arimo-Regular.ttf", "Carlito-Regular.ttf", "Tinos-Regular.ttf"),
    "dejavu_sans.ttf": ("DejaVuSans.ttf",),
    "nanum_square.ttf": ("NanumSquareR.ttf",),
    "inter_display_medium.otf": ("InterDisplay-Medium.otf",),
}
LICENSE_PACKAGE_HINTS = ("liberation2", "noto-core", "roboto-unhinted", "croscore", "dejavu-core", "fonts-nanum", "fonts-inter")
ASCII = "".join(chr(code) for code in range(32, 127))
SUPPORTED_CHARS = ASCII[1:]

def resolve_fonts():
    root = Path("/usr/share/fonts")
    available = [p for p in root.rglob("*") if p.is_file()]
    resolved = {}
    for output_name, candidates in FONT_CANDIDATES.items():
        source = next((p for name in candidates for p in available if p.name.lower() == name.lower()), None)
        if source is None:
            raise SystemExit(f"GPT_FONT_BUNDLE_FONT_NOT_INSTALLED: {output_name}; candidates={candidates}")
        resolved[output_name] = source
    return resolved

def resolve_licenses():
    docs = list(Path("/usr/share/doc").glob("*/copyright"))
    result = {}
    for package in LICENSE_PACKAGE_HINTS:
        license_file = next((p for p in docs if package in p.parent.name.lower()), None)
        if license_file is None:
            raise SystemExit(f"GPT_FONT_BUNDLE_LICENSE_MISSING: {package}")
        result[f"LICENSE-{package}.txt"] = license_file
    return result

def subset_font(source, target):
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

def main():
    if len(sys.argv) != 2:
        raise SystemExit("usage: build_gpt_style_font_bundle.py OUTPUT.zip")
    output = Path(sys.argv[1])
    output.parent.mkdir(parents=True, exist_ok=True)
    fonts, licenses = resolve_fonts(), resolve_licenses()
    with tempfile.TemporaryDirectory(prefix="gpt-v044-fonts-") as tmp:
        root = Path(tmp)
        for name, source in fonts.items():
            subset_font(source, root / name)
        font_map = {character: list(fonts) for character in SUPPORTED_CHARS}
        (root / "font_paths.json").write_text(json.dumps(font_map, sort_keys=True), encoding="utf-8")
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as bundle:
            for name in fonts:
                bundle.write(root / name, arcname=name)
            bundle.write(root / "font_paths.json", arcname="font_paths.json")
            for name, source in licenses.items():
                bundle.write(source, arcname=name)
    with zipfile.ZipFile(output) as bundle:
        names = set(bundle.namelist())
        if not set(fonts).issubset(names) or "font_paths.json" not in names:
            raise SystemExit("GPT_FONT_BUNDLE_SELF_CHECK_FAILED")
        if len(json.loads(bundle.read("font_paths.json"))) != len(SUPPORTED_CHARS):
            raise SystemExit("GPT_FONT_BUNDLE_CHARACTER_MAP_SELF_CHECK_FAILED")
    print(f"GPT 0.4.4 font bundle: {output.stat().st_size} bytes")
if __name__ == "__main__":
    main()