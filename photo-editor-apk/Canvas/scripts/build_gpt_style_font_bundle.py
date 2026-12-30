#!/usr/bin/env python3
"""Build a compact, licensed ASCII font bundle from fonts installed on the CI runner."""
from __future__ import annotations

import json
import sys
import tempfile
import zipfile
from pathlib import Path

from fontTools.ttLib import TTFont
from fontTools.subset import Options, Subsetter

FONT_CANDIDATES = {
    "liberation_narrow.ttf": (
        "LiberationSansNarrow-Regular.ttf", "LiberationSans-Regular.ttf",
    ),
    "noto_extra_condensed.ttf": (
        "NotoSans-ExtraCondensedLight.ttf", "NotoSans-Regular.ttf",
    ),
    "roboto_condensed.ttf": (
        "RobotoCondensed-Light.ttf", "Roboto-Regular.ttf",
    ),
    "nimbus_narrow.otf": (
        "NimbusSansNarrow-Regular.otf", "NimbusSans-Regular.otf",
    ),
    "noto_semicondensed.ttf": (
        "NotoSans-SemiCondensedExtraLight.ttf", "NotoSans-Regular.ttf",
    ),
}
LICENSE_PACKAGE_HINTS = ("liberation", "noto", "roboto", "urw-base35", "dejavu")
ASCII = "".join(chr(code) for code in range(32, 127))
SUPPORTED_CHARS = ASCII[1:]

def resolve_fonts() -> dict[str, Path]:
    root = Path("/usr/share/fonts")
    if not root.is_dir():
        raise SystemExit("GPT_FONT_BUNDLE_SYSTEM_FONT_DIRECTORY_MISSING")
    available = [path for path in root.rglob("*") if path.is_file()]
    resolved: dict[str, Path] = {}
    for output_name, candidates in FONT_CANDIDATES.items():
        selected = None
        for candidate in candidates:
            selected = next((p for p in available if p.name.lower() == candidate.lower()), None)
            if selected:
                break
        if selected is None:
            raise SystemExit(
                "GPT_FONT_BUNDLE_FONT_NOT_INSTALLED: "
                + output_name + "; candidates=" + ",".join(candidates)
            )
        resolved[output_name] = selected
    return resolved

def resolve_licenses() -> dict[str, Path]:
    doc_root = Path("/usr/share/doc")
    files = list(doc_root.glob("*/copyright")) if doc_root.is_dir() else []
    result: dict[str, Path] = {}
    for hint in LICENSE_PACKAGE_HINTS:
        selected = next(
            (p for p in files if hint in p.parent.name.lower()),
            None,
        )
        if selected:
            result["LICENSE-" + hint.replace("-", "_") + ".txt"] = selected
    if len(result) < 3:
        raise SystemExit("GPT_FONT_BUNDLE_LICENSE_FILES_MISSING: " + ",".join(sorted(result)))
    return result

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
    if len(sys.argv) != 2:
        raise SystemExit("usage: build_gpt_style_font_bundle.py OUTPUT.zip")
    output = Path(sys.argv[1])
    output.parent.mkdir(parents=True, exist_ok=True)
    fonts = resolve_fonts()
    licenses = resolve_licenses()
    with tempfile.TemporaryDirectory(prefix="gpt-v044-fonts-") as tmp:
        root = Path(tmp)
        for name, source in fonts.items():
            subset_font(source, root / name)
        path_map = {character: list(fonts.keys()) for character in SUPPORTED_CHARS}
        (root / "font_paths.json").write_text(
            json.dumps(path_map, ensure_ascii=False, sort_keys=True), encoding="utf-8"
        )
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
    print("GPT 0.4.4 font bundle: %d bytes; fonts=%s; licenses=%s" % (
        output.stat().st_size, ",".join(fonts), ",".join(licenses),
    ))

if __name__ == "__main__":
    main()
