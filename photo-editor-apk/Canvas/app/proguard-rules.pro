# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0

# Keep ML Kit's public text-recognition entry point and component factories intact.
# R8 previously merged TextRecognition.getClient() into an unrelated GMS class;
# retain the ML Kit classes used by manifest-based component discovery.
-keep class com.google.mlkit.vision.text.TextRecognition { *; }
-keep class com.google.mlkit.vision.text.internal.** { *; }
-keep class com.google.mlkit.vision.text.bundled.common.** { *; }

# Keep the component-discovered ML Kit text recognizer implementation stable in release builds.
