package com.adam.photoframe

import android.graphics.Bitmap
import android.graphics.PointF
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * On-device, offline face detection (ML Kit) used to aim the Ken Burns pan/zoom at people
 * instead of a random corner. Results are cached per photo id (and negatives cached too) so
 * the detector runs at most once per photo. Every path is guarded: if detection fails, is slow,
 * or the model is unavailable, we return null and the caller falls back to a random pan.
 */
object FaceFinder {
    private const val TAG = "FaceFinder"
    private val NONE = PointF(-1f, -1f)

    // Small LRU of normalized face centers (0..1). NONE = "looked, found no face".
    private val cache = object : LinkedHashMap<String, PointF>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PointF>?) = size > 250
    }

    private val detector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.12f)
                .build()
        )
    }

    /** Normalized center (0..1) of the largest face in [bmp], or null if none / detection failed. */
    suspend fun center(id: String, bmp: Bitmap): PointF? {
        synchronized(cache) { cache[id] }?.let { return if (it === NONE) null else it }
        val found = try { withTimeoutOrNull(350L) { detect(bmp) ?: NONE } ?: return null }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { return null }
        val store = found
        synchronized(cache) { cache[id] = store }
        return if (store === NONE) null else store
    }

    private suspend fun detect(bmp: Bitmap): PointF? = suspendCancellableCoroutine { cont ->
        try {
            detector.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { faces ->
                    val f = faces.maxByOrNull { it.boundingBox.width().toLong() * it.boundingBox.height() }
                    val pt = f?.boundingBox?.let {
                        PointF(
                            (it.exactCenterX() / bmp.width).coerceIn(0f, 1f),
                            (it.exactCenterY() / bmp.height).coerceIn(0f, 1f)
                        )
                    }
                    if (cont.isActive) cont.resume(pt)
                }
                .addOnFailureListener { if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException("Face detection failed"))) }
        } catch (e: Exception) { if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException("Face detection failed"))) }
    }
}
