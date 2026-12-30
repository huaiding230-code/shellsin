#!/usr/bin/env python3
"""Build the compact offline multi-style 0-9 raster typeface library for Photo Editor."""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import shutil
import tempfile
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import numpy as np
from PIL import Image, ImageDraw, ImageFont, __version__ as pillow_version

CHARSET = tuple("0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz")


# Pinned content hashes are Git blob SHAs from the official google/fonts repository.
# Only variable font binaries are fetched during CI; the APK receives raster templates only.
GOOGLE_FONT_SPECS = [
    {
        "family": "Google Sans",
        "font_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/googlesans/GoogleSans%5BGRAD%2Copsz%2Cwght%5D.ttf",
        "font_blob_sha": "a5e76cc713206f1cfe9a7fc31cc1b6f035034d81",
        "license_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/googlesans/OFL.txt",
        "license_blob_sha": "035131accc0d7bc0ec5880f906800ebe1b1f854f",
        "filename": "GoogleSans.ttf",
        "axes": ("GRAD", "opsz", "wght"),
        "styles": (("Regular", (0, 18, 400)), ("Bold", (0, 18, 700))),
    },
    {
        "family": "Inter",
        "font_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf",
        "font_blob_sha": "047c92f6e2212473dc436020afed689527076d44",
        "license_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/inter/OFL.txt",
        "license_blob_sha": "21f6aff961064c2e429f570995e446bcdd555422",
        "filename": "Inter.ttf",
        "axes": ("opsz", "wght"),
        "styles": (("Regular", (14, 400)), ("Bold", (14, 700))),
    },
    {
        "family": "Open Sans",
        "font_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/opensans/OpenSans%5Bwdth%2Cwght%5D.ttf",
        "font_blob_sha": "9db85693b027f3b05f6d77471d215f20707127c1",
        "license_url": "https://raw.githubusercontent.com/google/fonts/main/ofl/opensans/OFL.txt",
        "license_blob_sha": "d762c3c4629d0950bfcb101ea82dd52b4ebf3707",
        "filename": "OpenSans.ttf",
        "axes": ("wdth", "wght"),
        "styles": (("Regular", (100, 400)), ("Bold", (100, 700))),
    },
]


# Expand coverage for common receipt, terminal, and Android UI numeral families.
# Google Fonts are hash-pinned; only raster glyph templates are included in the APK.
GOOGLE_FONT_SPECS.extend([
    {"family":"Roboto Mono","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/robotomono/RobotoMono%5Bwght%5D.ttf","font_blob_sha":"f21d1d716bce3cc756bc618d32be71ce6f733f81","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/robotomono/OFL.txt","license_blob_sha":"8e7df338d36eb52c49548ecc58afcb7eb3f73898","filename":"RobotoMono.ttf","axes":("wght",),"styles":(("Regular",(400,)),("Medium",(500,)),("SemiBold",(600,)),("Bold",(700,)))},
    {"family":"Source Code Pro","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/sourcecodepro/SourceCodePro%5Bwght%5D.ttf","font_blob_sha":"4d668281b3b2c6d699b5569e49bd60121152125f","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/sourcecodepro/OFL.txt","license_blob_sha":"d154618a7d0ca5a850c562e04f634ab2d218ee92","filename":"SourceCodePro.ttf","axes":("wght",),"styles":(("Regular",(400,)),("Medium",(500,)),("SemiBold",(600,)),("Bold",(700,)))},
    {"family":"Inconsolata","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/inconsolata/Inconsolata%5Bwdth%2Cwght%5D.ttf","font_blob_sha":"94747bd08d6314fa643f0bfbdf2ab70fd02f7aec","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/inconsolata/OFL.txt","license_blob_sha":"65f04cae46c0b8c7b0cd143adc6d09952497d28d","filename":"Inconsolata.ttf","axes":("wdth","wght"),"styles":(("Regular",(100,400)),("Medium",(100,500)),("SemiBold",(100,600)),("Bold",(100,700)))},
    {"family":"JetBrains Mono","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/jetbrainsmono/JetBrainsMono%5Bwght%5D.ttf","font_blob_sha":"aa310be8b717fe3774f9444dd89d5f4101cc6d10","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/jetbrainsmono/OFL.txt","license_blob_sha":"821a3dac22aff15a1f1c9689a1d79c45bb58ca39","filename":"JetBrainsMono.ttf","axes":("wght",),"styles":(("Regular",(400,)),("Medium",(500,)),("SemiBold",(600,)),("Bold",(700,)))},
    {"family":"Fira Code","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/firacode/FiraCode%5Bwght%5D.ttf","font_blob_sha":"83f2b3875f734f135154f18bb4f13d4075186927","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/firacode/OFL.txt","license_blob_sha":"67a0efa49f31cd2e9843a03d49e21fb400a450b3","filename":"FiraCode.ttf","axes":("wght",),"styles":(("Regular",(400,)),("Medium",(500,)),("SemiBold",(600,)),("Bold",(700,)))},
    {"family":"Noto Sans Mono","font_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/notosansmono/NotoSansMono%5Bwdth%2Cwght%5D.ttf","font_blob_sha":"07ecc66508b893f34f09d20951039ac9c136f3b5","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/notosansmono/OFL.txt","license_blob_sha":"6843f31878c9945e1e71e1baa275546b4eefead8","filename":"NotoSansMono.ttf","axes":("wdth","wght"),"styles":(("Regular",(100,400)),("Medium",(100,500)),("SemiBold",(100,600)),("Bold",(100,700)))},
])

GOOGLE_STATIC_FONT_SPECS = [
    {"family":"IBM Plex Mono","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/OFL.txt","license_blob_sha":"c35c4c618fab33da8695177b3a6cefe0810b7b28","styles":(
        ("Regular","IBMPlexMono-Regular.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/IBMPlexMono-Regular.ttf","0c9770d5183ba60dc4350d3e011b782a320761ae",400),
        ("Medium","IBMPlexMono-Medium.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/IBMPlexMono-Medium.ttf","33c546f68b6007a45a3f10e845523abb2db25399",500),
        ("SemiBold","IBMPlexMono-SemiBold.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/IBMPlexMono-SemiBold.ttf","8f8998a139d8f61d3b96bdd3b512fca501a1f6b9",600),
        ("Bold","IBMPlexMono-Bold.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/ibmplexmono/IBMPlexMono-Bold.ttf","17b406d221e7f27179344707bd543fb8470728ac",700))},
    {"family":"Space Mono","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/spacemono/OFL.txt","license_blob_sha":"a72b0a7845bec3214559673ffeba60c816a21841","styles":(
        ("Regular","SpaceMono-Regular.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/spacemono/SpaceMono-Regular.ttf","1cfa3653dc8ddb7aa9f4ef1c9c581e9516137e6e",400),
        ("Bold","SpaceMono-Bold.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/spacemono/SpaceMono-Bold.ttf","2c4f2682f915d988e7314544ff7c9e38c8c733f5",700))},
    {"family":"DM Mono","license_url":"https://raw.githubusercontent.com/google/fonts/main/ofl/dmmono/OFL.txt","license_blob_sha":"01450afc0769581ef9548569b1214d88ee28cd1a","styles":(
        ("Light","DMMono-Light.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/dmmono/DMMono-Light.ttf","19d28f0f709ec8bd33689ebf2b63a56378510f7b",300),
        ("Regular","DMMono-Regular.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/dmmono/DMMono-Regular.ttf","1cdda9146d31e5dfb28cf299548b73f502142ccc",400),
        ("Medium","DMMono-Medium.ttf","https://raw.githubusercontent.com/google/fonts/main/ofl/dmmono/DMMono-Medium.ttf","3e7a7634be5f0c2414f71f459c63c521ce59c5f2",500))},
]

def git_blob_sha(content: bytes) -> str:
    header = b"blob " + str(len(content)).encode("ascii") + b"\0"
    return hashlib.sha1(header + content).hexdigest()


def download_verified_google_asset(url: str, expected_blob_sha: str, label: str) -> bytes:
    request = Request(
        url,
        headers={"User-Agent": "PhotoEditor-GoogleFonts-Builder/1.0"},
    )
    content = None
    last_error = None
    retryable_statuses = {408, 425, 429, 500, 502, 503, 504}
    for attempt in range(5):
        try:
            with urlopen(request, timeout=45) as response:
                content = response.read(16 * 1024 * 1024 + 1)
            break
        except HTTPError as exc:
            last_error = exc
            if exc.code not in retryable_statuses:
                break
            retry_after = exc.headers.get("Retry-After") if exc.headers else None
        except (URLError, TimeoutError, ConnectionError, OSError) as exc:
            last_error = exc
            retry_after = None
        if attempt < 4:
            try:
                server_delay = float(retry_after) if retry_after else 0.0
            except (TypeError, ValueError):
                server_delay = 0.0
            backoff = min(1.5 * (2 ** attempt), 12.0)
            delay = max(backoff, min(server_delay, 20.0)) + random.uniform(0.15, 0.95)
            print(
                f"Temporary Google Fonts download failure for {label}; "
                f"retry {attempt + 2}/5 in {delay:.1f}s: {last_error}"
            )
            time.sleep(delay)
    if content is None:
        raise RuntimeError(
            f"GOOGLE_FONT_DOWNLOAD_FAILED_AFTER_RETRIES: {label}: {last_error}"
        ) from last_error
    if len(content) > 16 * 1024 * 1024:
        raise RuntimeError(f"GOOGLE_FONT_ASSET_TOO_LARGE: {label}")
    actual_blob_sha = git_blob_sha(content)
    if actual_blob_sha != expected_blob_sha:
        raise RuntimeError(
            f"GOOGLE_FONT_CONTENT_HASH_MISMATCH: {label}: "
            f"expected={expected_blob_sha} actual={actual_blob_sha}"
        )
    return content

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


# Android fallback/system text family (Roboto itself is already included above).
SPECS.extend([
    ("/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf", "Noto Sans", "Regular", "SIL Open Font License 1.1"),
    ("/usr/share/fonts/truetype/noto/NotoSans-Bold.ttf", "Noto Sans", "Bold", "SIL Open Font License 1.1"),
])


def render_mask(
    path: Path,
    character: str,
    variation_axes: tuple[int, ...] | None = None,
) -> np.ndarray:
    font = ImageFont.truetype(str(path), 72)
    if variation_axes is not None:
        if not hasattr(font, "set_variation_by_axes") or not hasattr(font, "get_variation_axes"):
            raise RuntimeError(f"VARIABLE_FONT_AXES_UNSUPPORTED: {path}")
        available_axes = font.get_variation_axes()
        if len(available_axes) != len(variation_axes):
            raise RuntimeError(
                f"VARIABLE_FONT_AXIS_COUNT_MISMATCH: {path}: "
                f"expected={len(variation_axes)} actual={len(available_axes)}"
            )
        font.set_variation_by_axes(list(variation_axes))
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


def copy_package_notices(
    output: Path,
    google_font_licenses: dict[str, bytes],
) -> None:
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
    }
    for label, choices in package_notices.items():
        source = next((Path(path) for path in choices if Path(path).is_file()), None)
        if source is None:
            raise RuntimeError(f"FONT_LICENSE_NOTICE_MISSING: {label}")
        shutil.copyfile(source, destination / f"{label}-copyright.txt")

    noto_core_source = Path("/usr/share/doc/fonts-noto-core/copyright")
    if not noto_core_source.is_file():
        raise RuntimeError("FONT_LICENSE_NOTICE_MISSING: noto-core")
    combined_notice = [
        "Noto Core package copyright and license notice",
        noto_core_source.read_text(encoding="utf-8", errors="replace"),
    ]
    for family, license_content in google_font_licenses.items():
        combined_notice.extend([
            "",
            "=" * 72,
            f"{family} — Google Fonts official distribution",
            "Source: https://github.com/google/fonts",
            "=" * 72,
            license_content.decode("utf-8"),
        ])
    (destination / "noto-core-and-google-fonts-licenses.txt").write_text(
        "\n".join(combined_notice),
        encoding="utf-8",
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True)
    args = parser.parse_args()

    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)

    # Temporary font binaries are build-time inputs only and are never packaged.
    with tempfile.TemporaryDirectory(prefix="photo-editor-google-fonts-") as temp_dir:
        fonts = []
        seen = set()
        for raw_path, family, style, license_name in SPECS:
            path = Path(raw_path)
            if not path.is_file() or path in seen:
                continue
            seen.add(path)
            font_hash = hashlib.sha256(path.read_bytes()).hexdigest()
            fonts.append({
                "path": path,
                "family": family,
                "style": style,
                "license": license_name,
                "sha256": font_hash,
                "variation_axes": None,
                "source": "Ubuntu font package",
            })

        missing_fonts = [
            raw_path for raw_path, _, _, _ in SPECS if not Path(raw_path).is_file()
        ]

        google_font_licenses = {}
        for spec in GOOGLE_FONT_SPECS:
            font_data = download_verified_google_asset(
                spec["font_url"], spec["font_blob_sha"], f"{spec['family']} font"
            )
            license_data = download_verified_google_asset(
                spec["license_url"],
                spec["license_blob_sha"],
                f"{spec['family']} OFL license",
            )
            font_path = Path(temp_dir) / spec["filename"]
            font_path.write_bytes(font_data)
            google_font_licenses[spec["family"]] = license_data
            font_hash = hashlib.sha256(font_data).hexdigest()

            for style, axis_values in spec["styles"]:
                fonts.append({
                    "path": font_path,
                    "family": spec["family"],
                    "style": style,
                    "license": "SIL Open Font License 1.1",
                    "sha256": font_hash,
                    "variation_axes": axis_values,
                    "source": "Google Fonts official repository",
                    "source_url": spec["font_url"],
                    "weight": axis_values[-1],
                })

        for spec in GOOGLE_STATIC_FONT_SPECS:
            license_data = download_verified_google_asset(
                spec["license_url"], spec["license_blob_sha"],
                f"{spec['family']} OFL license",
            )
            google_font_licenses[spec["family"]] = license_data
            for style, filename, font_url, font_blob_sha, weight in spec["styles"]:
                font_data = download_verified_google_asset(
                    font_url, font_blob_sha, f"{spec['family']} {style} font"
                )
                font_path = Path(temp_dir) / filename
                font_path.write_bytes(font_data)
                fonts.append({
                    "path": font_path, "family": spec["family"], "style": style,
                    "license": "SIL Open Font License 1.1",
                    "sha256": hashlib.sha256(font_data).hexdigest(),
                    "variation_axes": None,
                    "source": "Google Fonts official repository",
                    "source_url": font_url, "weight": weight,
                })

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
                glyph = render_mask(font["path"], character, font["variation_axes"])
                offsets.append(len(packed))
                shapes.append(glyph.shape)
                packed.extend(np.packbits(glyph.reshape(-1)).tobytes())
            metadata.append({
                "name": f"{font['family']} {font['style']}",
                "family": font["family"],
                "style": font["style"],
                "license": font["license"],
                "sha256": font["sha256"],
                "source": font["source"],
                "source_url": font.get("source_url"),
                "weight": font.get("weight"),
                "variation_axes": font.get("variation_axes"),
            })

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
            google_styles = [
                item for item in decoded_metadata
                if item["source"] == "Google Fonts official repository"
            ]
            expected_google_style_count = (
                sum(len(item["styles"]) for item in GOOGLE_FONT_SPECS)
                + sum(len(item["styles"]) for item in GOOGLE_STATIC_FONT_SPECS)
            )
            if len(google_styles) != expected_google_style_count:
                raise RuntimeError(
                    "GOOGLE_FONT_STYLE_COUNT_MISMATCH: "
                    f"expected={expected_google_style_count} actual={len(google_styles)}"
                )
            expected_families = {
                "Google Sans", "Inter", "Open Sans", "Roboto Mono",
                "Source Code Pro", "Inconsolata", "JetBrains Mono",
                "Fira Code", "Noto Sans Mono", "IBM Plex Mono",
                "Space Mono", "DM Mono",
            }
            actual_families = {item["family"] for item in google_styles}
            if expected_families - actual_families:
                raise RuntimeError(
                    "GOOGLE_FONT_FAMILIES_MISSING: "
                    + ", ".join(sorted(expected_families - actual_families))
                )

        copy_package_notices(output, google_font_licenses)
        print(json.dumps({
            "version": f"v4_{len(fonts)}_styles_ascii_alphanumeric_google_fonts",
            "font_count": len(fonts),
            "glyph_count": len(fonts) * len(CHARSET),
            "google_font_styles": [
                f"{item['family']} {item['style']}" for item in google_styles
            ],
            "missing_source_paths": missing_fonts,
            "charset": "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
            "pillow": pillow_version,
            "size_bytes": output.stat().st_size,
            "sha256": hashlib.sha256(output.read_bytes()).hexdigest(),
            "fonts": [f"{font['family']} {font['style']}" for font in fonts],
        }, indent=2))


if __name__ == "__main__":
    main()
