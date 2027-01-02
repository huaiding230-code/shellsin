package dev.shell.photoeditor.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonReferenceReplacementFallbackTest {
    @Test
    fun styleNotConfidentUsesPixelArchiveSurfaceFallback() {
        assertTrue(
            isRecoverableWatermarkSurfaceFailure(
                "ANDROID_WATERMARK_ROUTE_FAILED: WATERMARK_STYLE_NOT_CONFIDENT: " +
                    """{"ring_background_median":214.5,"bright_contrast":40.5,"dark_contrast":-6.0}"""
            )
        )
    }

    @Test
    fun noNaturalLocalExemplarUsesPixelArchiveSurfaceFallback() {
        assertTrue(
            isRecoverableWatermarkSurfaceFailure(
                "ANDROID_WATERMARK_ROUTE_FAILED: WATERMARK_SURFACE_REPAIR_NO_NATURAL_LOCAL_EXEMPLAR: " +
                    """{"alternate_search_attempts":[{"window":"primary","result":"no_natural_donor"}]}"""
            )
        )
    }

    @Test
    fun unrelatedFailuresRemainFailClosed() {
        assertFalse(
            isRecoverableWatermarkSurfaceFailure(
                "ANDROID_WATERMARK_ROUTE_FAILED: WATERMARK_FINAL_EDGE_JAGGEDNESS_MISSING"
            )
        )
        assertFalse(
            isRecoverableWatermarkSurfaceFailure(
                "WATERMARK_STYLE_NOT_CONFIDENT without Android watermark route prefix"
            )
        )
        assertFalse(
            isRecoverableWatermarkSurfaceFailure(
                "ANDROID_WATERMARK_ROUTE_FAILED: WATERMARK_OCR_PIXEL_BINDING_FAILED"
            )
        )
    }
}
