"""Chaquopy entry point loading the byte-identical tested GPT 0.4.4 adapter."""
from __future__ import annotations
import lzma
import sys
import types

_impl = None

def replace_batch_from_android_bytes(encoded_image, requests_json, ocr_hints_json,
                                     block_size=25, threshold_c=11, inpaint_radius=2.0,
                                     font_paths_json=b"", engine_source_xz=b"", adapter_source_xz=b""):
    global _impl
    if _impl is None:
        payload = bytes(adapter_source_xz or b"")
        if not payload.startswith(b"\xfd7zXZ\x00"):
            raise RuntimeError("ANDROID_GPT_V044_ADAPTER_ASSET_MISSING_OR_INVALID")
        source = lzma.decompress(payload)
        module = types.ModuleType("_gpt_android_reference_adapter_impl")
        module.__file__ = "<apk-assets>/gpt_android_reference_adapter.py"
        sys.modules[module.__name__] = module
        try:
            exec(compile(source, module.__file__, "exec"), module.__dict__)
        except Exception:
            sys.modules.pop(module.__name__, None)
            raise
        _impl = module
    return _impl.replace_batch_from_android_bytes(
        encoded_image, requests_json, ocr_hints_json,
        block_size, threshold_c, inpaint_radius,
        font_paths_json, engine_source_xz,
    )
