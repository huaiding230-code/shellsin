# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0

# PaddleOCR uses model-driven ONNX inference and native OpenCV/ONNX bindings.
-keep class com.paddle.ocr.** { *; }
-keep class ai.onnxruntime.** { *; }
