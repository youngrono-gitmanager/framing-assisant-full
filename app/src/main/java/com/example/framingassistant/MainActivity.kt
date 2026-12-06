package com.example.framingassistant

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat

/**
 * Wires permission -> CameraX lifecycle binding -> tap-to-lock -> overlay updates -> auto capture.
 * UI is built in code (no XML, no Compose, no AppCompat) to keep the APK and RAM footprint tiny.
 */
class MainActivity : ComponentActivity(), CompositionAnalyzer.Listener {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private var cameraManager: CameraManager? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else { Toast.makeText(this, "Camera permission is required", Toast.LENGTH_LONG).show(); finish() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera()
        else permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun buildUi() {
        val root = FrameLayout(this)
        val match = ViewGroup.LayoutParams.MATCH_PARENT

        previewView = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER   // overlay maths assumes scale-to-cover + centre crop
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE   // SurfaceView: cheapest path
        }
        overlay = OverlayView(this)

        val unlock = Button(this).apply {
            text = "Unlock"
            setOnClickListener { cameraManager?.analyzer?.clearLock() }
        }

        root.addView(previewView, FrameLayout.LayoutParams(match, match))
        root.addView(overlay, FrameLayout.LayoutParams(match, match))
        root.addView(unlock, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = 24 })
        setContentView(root)
    }

    private fun startCamera() {
        val cm = CameraManager(this, this, previewView, this)
        cameraManager = cm

        overlay.onViewSized = { w, h -> cm.analyzer.setViewSize(w.toFloat(), h.toFloat()) }
        if (overlay.width > 0) cm.analyzer.setViewSize(overlay.width.toFloat(), overlay.height.toFloat())
        overlay.onSubjectTap = { x, y -> cm.analyzer.requestLock(x, y) }   // tap-to-lock (view coords)

        cm.start()
    }

    // ---- CompositionAnalyzer.Listener (called on the analysis thread) ----
    override fun onGuidance(state: GuidanceState) = overlay.update(state)

    override fun onAutoCaptureTriggered() {
        runOnUiThread {
            vibrate()
            cameraManager?.takePhoto { uri ->
                Toast.makeText(this, if (uri != null) "Saved to Pictures/FramingAssistant" else "Capture failed",
                    Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val v = getSystemService(Vibrator::class.java) ?: return
        v.vibrate(VibrationEffect.createOneShot(120, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    override fun onDestroy() {
        cameraManager?.shutdown()
        super.onDestroy()
    }
}
