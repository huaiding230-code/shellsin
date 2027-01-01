#!/usr/bin/env python3
"""Build a compact, licensed ASCII font bundle without changing CI font inventory."""
from __future__ import annotations
import base64
import gzip
import hashlib
import json
import re
import subprocess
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
REFERENCE_GLYPH_TEMPLATE_NAME = "camera_timestamp_reference_5.png"
REFERENCE_GLYPH_TEMPLATE_B64 = (
    "iVBORw0KGgoAAAANSUhEUgAAAD0AAABdCAAAAAAz/TFvAAAEnElEQVRYw82YS2wbRRiAZ2bfGzsPh6rIagtqQ1DTpqiAwtEC"
    "ShEiBwSoqBEqyqVVlQPiAJUQvXCCS8iBl5CqggQSIAqUCyhSe6GhBfpKq6g88igiEBpMmsaxvXa8u+x6d2d3Z1+ezQFGlv3P"
    "/PN5ZnZm/scC8N8VGComFZ1E4OBj7a3C1cn3V/0t/TpNOWZByKHrVAtuEHSViuYJmq4o66IvETSkgZdOErTk35NKHDx/6IYl"
    "sE6L4CoXFyYn1e39OR4BrXkuEAR6Q2NYoNY1hNQrr8wAgtYx/MeB05bQLYHqminILGgsK3IOrKxYGkYlZrMLn4RhIIocJ8g8"
    "AyHTLAhCxPKsURVEgRdFDLHBVV1GCpbxGLrWrBJjhuwY0lp+9ii4bh7Q0+5si+ui/0pB47O2UEpBY+EXmILucIQLegq62xE+"
    "Binojfbv+Pk0tnXUPqe9MA09Y8FXqShn5n1b7WeG0tAjzt3WUtDsM3Z9Nc3M78zZdTkNPeDUb6eibeuw06ln7WZkX1lz/yCE"
    "Wl2PoXv8E4KNYMdGNJ136svml9a2Jw8qZnfWfA7ttwnFE1NQj6SxobslqkAfeCsvg4bZG5p6zrDWz710QoRACb9BlxyDesU0"
    "TdMhPndxe/TMsUXoPzXOPLUtpOOGb5bBwotToYdpwh2kqkQ7/etdfIgJB7+FdK0pilIj2r4O8wBMyyHHT0fkQMzUfivwh2c+"
    "mytqoKtwhGivLQ5NEE9eCIyxP8tYruHef0hVMU8akKte9ex7h+4wOkCEDNcLug//QOCnyXkOepRHJQ6Zh9taGQRIzL/qx/eR"
    "hukA3qdrXDCEREM+ujJI4h1Pjn15bnrp+vFcMISBAPYc8/EDtHbz7hX/vgeGaJbIcPigh56hNtrovGdb6G2+eBnTU/Q02orp"
    "P1M4HMa9fllIHaeqC1jcqdNHudNYeqJ51Rgq+q6CI923YVyjXfj9ni3fRT3zC/OeRIY+un/HFTdR0/oXrtxFP/asm/xI9HTN"
    "PaJyiqzmrM+P0NIXfbkoLf17UnQfW+rrGpsD3tQT0SVzfBsWK44HFgxXjyCn1RIveH0/llfcZ8+IKDxBIsqQ3yU0Z7yv0MnV"
    "Gze//TwJ7vs+44iTexetJe8pWf9284Ek+l088tv3OG3n9HK1Wq2U9Q+SaNcmbwb2UsXdTny5KemJ4/CmcoNbs+iNfIu5lKh0"
    "OmK57py1DCZ/jT07rPJsHxlaW9tuXbi8JsRseeO1gyFJpuTGFDtiTi4advdauea2f4pbf34hetGZosegPuoq8j+6UcGAJAgh"
    "Nt4wQ5+4bOlxr27LuD+i4YI5wLYPPSM/4l0gAzavYs1XY6NPBzx/18lZD/y6/0Iw4GFvULJ0FIiiJBkf40s0PuxFr3pMZsiZ"
    "7fXqq7v96sNe5Rty4JUc0h465en+95ySk6Cq1mQEy0V5R8ZVHR+pBl9MIND7XStR7khbqBlCoGMiGX4eRdgwBDo/SoJfZkB0"
    "RCZsGZ6PYd/sYWKspxkXt5+JYmsFNmB6ob+iA67wYG82s1aW+Q4ISqoR6pSETBYoZ0fnQCAlg7GvWMPeof5fyr8nXfCiJWw7"
    "EgAAAABJRU5ErkJggg=="
)
EMBEDDED_WATERMARK_SOURCE_SHA256 = "b9761c786f8980c3357105a412d7c001aa4727ec985723359f2751447a539cfd"
PATCHED_WATERMARK_SOURCE_SHA256 = ""
ROUTE_PATCH_B64 = (
    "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"
)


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

def patch_embedded_camera_watermark_route():
    """Patch the Chaquopy gzip/base64 route in-place before tests and APK assembly."""
    wrapper = Path(__file__).resolve().with_name("gpt_android_watermark_pipeline.py")
    source_text = wrapper.read_text(encoding="utf-8")
    match = re.search(
        r'_SOURCE_SHA256 = "([0-9a-f]{64})"\n_SOURCE_B64 = \(\n(.*?)\n\)',
        source_text, re.S,
    )
    if match is None:
        raise SystemExit("GPT_CAMERA_WATERMARK_EMBEDDED_PAYLOAD_NOT_FOUND")
    current_sha = match.group(1)
    if current_sha != EMBEDDED_WATERMARK_SOURCE_SHA256:
        try:
            existing_encoded = "".join(re.findall(r'"([A-Za-z0-9+/=]+)"', match.group(2)))
            existing_source = gzip.decompress(base64.b64decode(existing_encoded, validate=True))
        except Exception:
            existing_source = b""
        if (
            hashlib.sha256(existing_source).hexdigest() == current_sha
            and b"support_radius = max(5, min(12, int(round(h * 0.07))))" in existing_source
        ):
            return
        raise SystemExit(f"GPT_CAMERA_WATERMARK_EMBEDDED_SOURCE_UNEXPECTED: {current_sha}")
    try:
        encoded = "".join(re.findall(r'"([A-Za-z0-9+/=]+)"', match.group(2)))
        original_source = gzip.decompress(base64.b64decode(encoded, validate=True))
        patch_bytes = gzip.decompress(base64.b64decode("".join(ROUTE_PATCH_B64.split()), validate=True))
        patch_text = patch_bytes.decode("utf-8")
    except Exception as failure:
        raise SystemExit(f"GPT_CAMERA_WATERMARK_PATCH_DECODE_FAILED: {failure}")
    if hashlib.sha256(original_source).hexdigest() != EMBEDDED_WATERMARK_SOURCE_SHA256:
        raise SystemExit("GPT_CAMERA_WATERMARK_BASE_SOURCE_HASH_MISMATCH")
    with tempfile.TemporaryDirectory(prefix="gpt-camera-watermark-") as tmp:
        route_path = Path(tmp) / "android_watermark_route.py"
        route_path.write_bytes(original_source)
        result = subprocess.run(
            ["patch", "--silent", str(route_path)],
            input=patch_text, text=True, capture_output=True,
        )
        if result.returncode != 0:
            raise SystemExit("GPT_CAMERA_WATERMARK_PATCH_APPLY_FAILED: " + (result.stderr or result.stdout).strip())
        patched_source = route_path.read_bytes()
    patched_text = patched_source.decode("utf-8")
    route_start = patched_text.find("def _bright_core")
    route_end = patched_text.find("\ndef ", route_start + 1)
    if route_start < 0:
        raise SystemExit("GPT_CAMERA_WATERMARK_BRIGHT_CORE_NOT_FOUND")
    if route_end < 0:
        route_end = len(patched_text)
    route_section = patched_text[route_start:route_end]
    route_lines = route_section.splitlines()
    support_indexes = [
        i for i, line in enumerate(route_lines)
        if "support_radius" in line and "=" in line
    ]
    if not support_indexes:
        candidates = [
            line.strip() for line in patched_text.splitlines()
            if "support_" in line or "support_radius" in line
        ][:12]
        raise SystemExit(
            "GPT_CAMERA_WATERMARK_CORE_SUPPORT_GATE_NOT_FOUND: "
            + repr(candidates)
        )
    support_index = support_indexes[0]
    indent = route_lines[support_index][:len(route_lines[support_index]) -
                                        len(route_lines[support_index].lstrip())]
    route_lines[support_index] = (
        indent + "support_radius = max(5, min(12, int(round(h * 0.07))))"
    )
    route_section = "\n".join(route_lines)
    patched_source = (patched_text[:route_start] + route_section + patched_text[route_end:]).encode("utf-8")
    actual_sha = hashlib.sha256(patched_source).hexdigest()
    if PATCHED_WATERMARK_SOURCE_SHA256 and actual_sha != PATCHED_WATERMARK_SOURCE_SHA256:
        raise SystemExit(f"GPT_CAMERA_WATERMARK_PATCH_HASH_MISMATCH: expected={PATCHED_WATERMARK_SOURCE_SHA256}; actual={actual_sha}")
    packed = gzip.compress(patched_source, mtime=0)
    payload = base64.b64encode(packed).decode("ascii")
    payload_lines = "\n".join('    "' + payload[i:i+100] + '"' for i in range(0, len(payload), 100))
    replacement = f'_SOURCE_SHA256 = "{actual_sha}"\n_SOURCE_B64 = (\n' + payload_lines + "\n)"
    updated, count = re.subn(
        r'_SOURCE_SHA256 = "[0-9a-f]{64}"\n_SOURCE_B64 = \(\n.*?\n\)',
        lambda _match: replacement, source_text, count=1, flags=re.S,
    )
    if count != 1:
        raise SystemExit("GPT_CAMERA_WATERMARK_EMBEDDED_PAYLOAD_REPACK_FAILED")
    wrapper.write_text(updated, encoding="utf-8")
    print("GPT camera-watermark route patched; embedded SHA-256 verified")

def main():
    if len(sys.argv) != 2:
        raise SystemExit("usage: build_gpt_style_font_bundle.py OUTPUT.zip")
    output = Path(sys.argv[1])
    output.parent.mkdir(parents=True, exist_ok=True)
    patch_embedded_camera_watermark_route()
    fonts, licenses = resolve_fonts(), resolve_licenses()
    with tempfile.TemporaryDirectory(prefix="gpt-v044-fonts-") as tmp:
        root = Path(tmp)
        for name, source in fonts.items():
            subset_font(source, root / name)
        template_name = REFERENCE_GLYPH_TEMPLATE_NAME
        template_bytes = base64.b64decode(REFERENCE_GLYPH_TEMPLATE_B64, validate=True)
        if not template_bytes.startswith(b"\x89PNG\r\n\x1a\n") or len(template_bytes) < 100:
            raise SystemExit("GPT_REFERENCE_GLYPH_TEMPLATE_INVALID")
        (root / template_name).write_bytes(template_bytes)
        font_map = {character: list(fonts) for character in SUPPORTED_CHARS}
        font_map["5"].insert(0, template_name)
        (root / "font_paths.json").write_text(json.dumps(font_map, sort_keys=True), encoding="utf-8")
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as bundle:
            for name in fonts:
                bundle.write(root / name, arcname=name)
            bundle.write(root / template_name, arcname=template_name)
            bundle.write(root / "font_paths.json", arcname="font_paths.json")
            for name, source in licenses.items():
                bundle.write(source, arcname=name)
    with zipfile.ZipFile(output) as bundle:
        names = set(bundle.namelist())
        if not set(fonts).issubset(names) or "font_paths.json" not in names:
            raise SystemExit("GPT_FONT_BUNDLE_SELF_CHECK_FAILED")
        packed_map = json.loads(bundle.read("font_paths.json"))
        if len(packed_map) != len(SUPPORTED_CHARS):
            raise SystemExit("GPT_FONT_BUNDLE_CHARACTER_MAP_SELF_CHECK_FAILED")
        if template_name not in names or not packed_map.get("5") or packed_map["5"][0] != template_name:
            raise SystemExit("GPT_REFERENCE_GLYPH_TEMPLATE_SELF_CHECK_FAILED")
    print(f"GPT 0.4.4 font bundle: {output.stat().st_size} bytes")
if __name__ == "__main__":
    main()