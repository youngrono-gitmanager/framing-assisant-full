package com.example.framingassistant

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Owns the CameraX pipeline: Preview + ImageAnalysis (low-res YUV for the vision engine) + ImageCapture.
 * Note: this is our own class; it is unrelated to android.hardware.camera2.CameraManager.
 */
class CameraManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val previewView: PreviewView,
    listener: CompositionAnalyzer.Listener
) {
    // One serial thread for analysis AND ML Kit callbacks -> no locking needed inside the analyzer.
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    val analyzer = CompositionAnalyzer(analysisExecutor, listener)

    private var imageCapture: ImageCapture? = null

    fun start() {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            val provider = providerFuture.get()

            // Preview and analysis share a 4:3 sensor crop so the overlay maths matches what is on screen.
            val preview = Preview.Builder()
                .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }

            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(480, 640))                         // portrait 3:4, tiny = cheap on MT6739
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also { it.setAnalyzer(analysisExecutor, analyzer) }

            val capture = ImageCapture.Builder()
                .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            imageCapture = capture

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Camera bind failed", t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /** Saves a JPEG to Pictures/FramingAssistant via MediaStore (no storage permission needed on API 29+). */
    fun takePhoto(onResult: (Uri?) -> Unit) {
        val capture = imageCapture ?: return onResult(null)
        val name = "framing_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FramingAssistant")
        }
        val options = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).build()

        capture.takePicture(options, ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) = onResult(result.savedUri)
                override fun onError(e: ImageCaptureException) { Log.e(TAG, "Capture failed", e); onResult(null) }
            })
    }

    fun shutdown() {
        analyzer.release()
        analysisExecutor.shutdown()
    }

    private companion object { const val TAG = "CameraManager" }
}
