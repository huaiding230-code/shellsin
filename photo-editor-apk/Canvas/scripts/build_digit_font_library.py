#!/usr/bin/env python3
"""Build the compact offline multi-style 0-9 raster typeface library for Photo Editor."""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont, __version__ as pillow_version

CHARSET = tuple("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz")

SPECS = [
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf", "DejaVu Sans Mono", "Book", "Bitstream Vera License"),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Bold.ttf", "DejaVu Sans Mono", "Bold", "Bitstream Vera License"),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-Oblique.ttf", "DejaVu Sans Mono", "Oblique", "Bitstream Vera License"),
    ("/usr/share/fonts/truetype/dejavu/DejaVuSansMono-BoldOblique.ttf", "DejaVu Sans Mono", "Bold Oblique", "Bitstream Vera License"),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-Regular.ttf", "Liberation Mono", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-Bold.ttf", "Liberation Mono", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-Italic.ttf", "Liberation Mono", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/liberation/LiberationMono-BoldItalic.ttf", "Liberation Mono", "Bold Italic", "SIL Open Font License 1.1"),
]

for style, file in [
    ("Thin", "NotoSansMono-Thin.ttf"), ("ExtraLight", "NotoSansMono-ExtraLight.ttf"),
    ("Light", "NotoSansMono-Light.ttf"), ("Regular", "NotoSansMono-Regular.ttf"),
    ("Medium", "NotoSansMono-Medium.ttf"), ("SemiBold", "NotoSansMono-SemiBold.ttf"),
    ("Bold", "NotoSansMono-Bold.ttf"), ("Black", "NotoSansMono-Black.ttf"),
]:
    SPECS.append((f"/usr/share/fonts/truetype/noto/{file}", "Noto Sans Mono", style, "SIL Open Font License 1.1"))

for family, folder, license_name in [
    ("Cousine", "/usr/share/fonts/truetype/croscore", "Apache License 2.0"),
    ("Arimo", "/usr/share/fonts/truetype/croscore", "Apache License 2.0"),
    ("Tinos", "/usr/share/fonts/truetype/croscore", "Apache License 2.0"),
]:
    for style in ("Regular", "Bold", "Italic", "BoldItalic"):
        SPECS.append((f"{folder}/{family}-{style}.ttf", family, style, license_name))

for style, file in [
    ("Thin", "Roboto-Thin.ttf"), ("Light", "Roboto-Light.ttf"),
    ("Regular", "Roboto-Regular.ttf"), ("Medium", "Roboto-Medium.ttf"),
    ("Bold", "Roboto-Bold.ttf"), ("Black", "Roboto-Black.ttf"),
]:
    SPECS.append((
        f"/usr/share/fonts/truetype/roboto/unhinted/RobotoTTF/{file}",
        "Roboto", style, "Apache License 2.0",
    ))

for style, file in [
    ("Condensed Light", "RobotoCondensed-Light.ttf"),
    ("Condensed Regular", "RobotoCondensed-Regular.ttf"),
    ("Condensed Medium", "RobotoCondensed-Medium.ttf"),
    ("Condensed Bold", "RobotoCondensed-Bold.ttf"),
    ("Condensed Light Italic", "RobotoCondensed-LightItalic.ttf"),
    ("Condensed Medium Italic", "RobotoCondensed-MediumItalic.ttf"),
    ("Condensed Bold Italic", "RobotoCondensed-BoldItalic.ttf"),
]:
    SPECS.append((
        f"/usr/share/fonts/truetype/roboto/unhinted/{file}",
        "Roboto", style, "Apache License 2.0",
    ))

for style, file in [
    ("Hairline", "Lato-Hairline.ttf"), ("Light", "Lato-Light.ttf"),
    ("Regular", "Lato-Regular.ttf"), ("Medium", "Lato-Medium.ttf"),
    ("Semibold", "Lato-Semibold.ttf"), ("Bold", "Lato-Bold.ttf"),
    ("Heavy", "Lato-Heavy.ttf"), ("Black", "Lato-Black.ttf"),
]:
    SPECS.append((
        f"/usr/share/fonts/truetype/lato/{file}",
        "Lato", style, "SIL Open Font License 1.1",
    ))


# Additional mobile/UI typefaces. Only redistributable open-license families are
# included; OEM/vendor fonts with proprietary terms are deliberately excluded.
EXTRA_FONT_SPECS = [
    # Android's non-monospace Latin system family and display cut.
    ("/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf", "Noto Sans", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf", "Noto Sans", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSans-Italic.ttf", "Noto Sans", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSans-BoldItalic.ttf", "Noto Sans", "Bold Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSansDisplay-Regular.ttf", "Noto Sans Display", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSansDisplay-Bold.ttf", "Noto Sans Display", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSansDisplay-Italic.ttf", "Noto Sans Display", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSansDisplay-BoldItalic.ttf", "Noto Sans Display", "Bold Italic", "SIL Open Font License 1.1"),

    # Inter: a widely used modern mobile/app UI sans family.
    ("/usr/share/fonts/truetype/inter/Inter-Thin.ttf", "Inter", "Thin", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Light.ttf", "Inter", "Light", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Regular.ttf", "Inter", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Medium.ttf", "Inter", "Medium", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-SemiBold.ttf", "Inter", "SemiBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Bold.ttf", "Inter", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-ExtraBold.ttf", "Inter", "ExtraBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Black.ttf", "Inter", "Black", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-Italic.ttf", "Inter", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/inter/Inter-BoldItalic.ttf", "Inter", "Bold Italic", "SIL Open Font License 1.1"),

    # Open Sans: common humanist UI/body text family.
    ("/usr/share/fonts/truetype/open-sans/OpenSans-Light.ttf", "Open Sans", "Light", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-Regular.ttf", "Open Sans", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-Semibold.ttf", "Open Sans", "SemiBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-Bold.ttf", "Open Sans", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-ExtraBold.ttf", "Open Sans", "ExtraBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-Italic.ttf", "Open Sans", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/open-sans/OpenSans-BoldItalic.ttf", "Open Sans", "Bold Italic", "SIL Open Font License 1.1"),

    # IBM Plex family: proportional and condensed UI cuts plus monospaced digits.
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Thin.ttf", "IBM Plex Sans", "Thin", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-ExtraLight.ttf", "IBM Plex Sans", "ExtraLight", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Light.ttf", "IBM Plex Sans", "Light", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Regular.ttf", "IBM Plex Sans", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Medium.ttf", "IBM Plex Sans", "Medium", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-SemiBold.ttf", "IBM Plex Sans", "SemiBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Bold.ttf", "IBM Plex Sans", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-Italic.ttf", "IBM Plex Sans", "Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSans-BoldItalic.ttf", "IBM Plex Sans", "Bold Italic", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSansCondensed-Regular.ttf", "IBM Plex Sans Condensed", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexSansCondensed-Bold.ttf", "IBM Plex Sans Condensed", "Bold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexMono-Text.ttf", "IBM Plex Mono", "Text", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexMono-SemiBold.ttf", "IBM Plex Mono", "SemiBold", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/ibm-plex/IBMPlexMono-Thin.ttf", "IBM Plex Mono", "Thin", "SIL Open Font License 1.1"),

    # Ubuntu's humanist sans and matching monospaced family.
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-Th.ttf", "Ubuntu", "Thin", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-L.ttf", "Ubuntu", "Light", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-R.ttf", "Ubuntu", "Regular", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-M.ttf", "Ubuntu", "Medium", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-B.ttf", "Ubuntu", "Bold", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-RI.ttf", "Ubuntu", "Italic", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/Ubuntu-BI.ttf", "Ubuntu", "Bold Italic", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/UbuntuMono-R.ttf", "Ubuntu Mono", "Regular", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/UbuntuMono-B.ttf", "Ubuntu Mono", "Bold", "Ubuntu Font Licence 1.0"),
    ("/usr/share/fonts/truetype/ubuntu/UbuntuMono-RI.ttf", "Ubuntu Mono", "Italic", "Ubuntu Font Licence 1.0"),
]
SPECS.extend(EXTRA_FONT_SPECS)

REQUIRED_FAMILY_MIN_STYLES = {
    "Noto Sans": 4,
    "Noto Sans Display": 4,
    "Inter": 8,
    "Open Sans": 5,
    "IBM Plex Sans": 7,
    "IBM Plex Sans Condensed": 2,
    "IBM Plex Mono": 2,
    "Ubuntu": 5,
    "Ubuntu Mono": 2,
}


def render_mask(path: Path, character: str) -> np.ndarray:
    font = ImageFont.truetype(str(path), 72)
    bbox = font.getbbox(character)
    if bbox[2] <= bbox[0] or bbox[3] <= bbox[1]:
        raise RuntimeError(f"EMPTY_GLYPH: {path} {character}")
    pad = 5
    image = Image.new("L", (bbox[2] - bbox[0] + 2 * pad, bbox[3] - bbox[1] + 2 * pad), 0)
    ImageDraw.Draw(image).text((pad - bbox[0], pad - bbox[1]), character, fill=255, font=font)
    pixels = np.asarray(image, dtype=np.uint8)
    yy, xx = np.where(pixels > 24)
    if len(xx) == 0:
        raise RuntimeError(f"BLANK_GLYPH: {path} {character}")
    return (pixels[yy.min():yy.max() + 1, xx.min():xx.max() + 1] >= 128).astype(np.uint8)


def copy_package_notices(output: Path) -> None:
    destination = output.parent / "licenses" / "font-library"
    destination.mkdir(parents=True, exist_ok=True)
    package_notices = {
        "dejavu": (
            "/usr/share/doc/fonts-dejavu-core/copyright",
            "/usr/share/doc/fonts-dejavu/copyright",
        ),
        "liberation": (
            "/usr/share/doc/fonts-liberation2/copyright",
            "/usr/share/doc/fonts-liberation/copyright",
        ),
        "lato": ("/usr/share/doc/fonts-lato/copyright",),
        "roboto": ("/usr/share/doc/fonts-roboto-unhinted/copyright",),
        "noto-mono": ("/usr/share/doc/fonts-noto-mono/copyright",),
        "croscore": ("/usr/share/doc/fonts-croscore/copyright",),
        "noto-core": ("/usr/share/doc/fonts-noto-core/copyright",),
        "inter": ("/usr/share/doc/fonts-inter/copyright",),
        "open-sans": ("/usr/share/doc/fonts-open-sans/copyright",),
        "ibm-plex": ("/usr/share/doc/fonts-ibm-plex/copyright",),
        "ubuntu": ("/usr/share/doc/fonts-ubuntu/copyright",),
    }
    for label, choices in package_notices.items():
        source = next((Path(path) for path in choices if Path(path).is_file()), None)
        if source is None:
            raise RuntimeError(f"FONT_LICENSE_NOTICE_MISSING: {label}")
        shutil.copyfile(source, destination / f"{label}-copyright.txt")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True)
    args = parser.parse_args()

    fonts = []
    seen = set()
    for raw_path, family, style, license_name in SPECS:
        path = Path(raw_path)
        if not path.is_file() or path in seen:
            continue
        seen.add(path)
        font_hash = hashlib.sha256(path.read_bytes()).hexdigest()
        fonts.append({
            "path": path, "family": family, "style": style,
            "license": license_name, "sha256": font_hash,
        })
    missing_fonts = [raw_path for raw_path, _, _, _ in SPECS if not Path(raw_path).is_file()]
    family_counts = {}
    for font in fonts:
        family_counts[font["family"]] = family_counts.get(font["family"], 0) + 1
    insufficient_families = {
        family: {"actual": family_counts.get(family, 0), "required": minimum}
        for family, minimum in REQUIRED_FAMILY_MIN_STYLES.items()
        if family_counts.get(family, 0) < minimum
    }
    if insufficient_families:
        raise SystemExit(
            "FONT_LIBRARY_MOBILE_FAMILY_MISSING: "
            + json.dumps(insufficient_families, ensure_ascii=False)
            + f"; missing_paths={missing_fonts}"
        )

    if len(fonts) < 40:
        raise SystemExit(
            f"FONT_LIBRARY_INSUFFICIENT_STYLES: actual={len(fonts)} minimum=40; "
            f"missing={missing_fonts}"
        )

    packed = bytearray()
    offsets = []
    shapes = []
    metadata = []
    for font in fonts:
        for character in CHARSET:
            glyph = render_mask(font["path"], character)
            offsets.append(len(packed))
            shapes.append(glyph.shape)
            packed.extend(np.packbits(glyph.reshape(-1)).tobytes())
        metadata.append({
            "name": f"{font['family']} {font['style']}",
            "family": font["family"],
            "style": font["style"],
            "license": font["license"],
            "sha256": font["sha256"],
        })

    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        output,
        charset=np.asarray(CHARSET),
        metadata=np.asarray(json.dumps(metadata, ensure_ascii=False)),
        data=np.frombuffer(bytes(packed), dtype=np.uint8),
        offsets=np.asarray(offsets, dtype=np.int64),
        shapes=np.asarray(shapes, dtype=np.int32),
    )

    with np.load(output, allow_pickle=False) as check:
        decoded_metadata = json.loads(str(check["metadata"][()]))
        expected_glyph_count = len(fonts) * len(CHARSET)
        if len(decoded_metadata) != len(fonts) or check["shapes"].shape != (expected_glyph_count, 2):
            raise RuntimeError("FONT_LIBRARY_SELF_CHECK_FAILED")
        if check["offsets"].shape != (expected_glyph_count,) or check["data"].size == 0:
            raise RuntimeError("FONT_LIBRARY_DATA_SELF_CHECK_FAILED")
    copy_package_notices(output)
    print(json.dumps({
        "version": f"v3_{len(fonts)}_styles_ascii_alphanumeric",
        "font_count": len(fonts),
        "glyph_count": len(fonts) * len(CHARSET),
        "missing_source_paths": missing_fonts,
        "charset": "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
        "pillow": pillow_version,
        "size_bytes": output.stat().st_size,
        "sha256": hashlib.sha256(output.read_bytes()).hexdigest(),
        "fonts": [f"{font['family']} {font['style']}" for font in fonts],
    }, indent=2))


if __name__ == "__main__":
    main()
