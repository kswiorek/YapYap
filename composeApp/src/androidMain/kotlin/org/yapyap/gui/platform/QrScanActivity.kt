package org.yapyap.gui.platform

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.yapyap.composeapp.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Full-screen CameraX scanner for an invite QR; finishes with [EXTRA_TEXT] when a code decodes. */
class QrScanActivity : ComponentActivity() {
    private lateinit var analysisExecutor: ExecutorService
    private var provider: ProcessCameraProvider? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        analysisExecutor = Executors.newSingleThreadExecutor()
        val previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        val cancel = TextView(this).apply {
            text = getString(R.string.qr_scan_cancel)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(36, 32, 36, 32)
            setOnClickListener { finish() }
        }
        val hint = TextView(this).apply {
            text = getString(R.string.qr_scan_hint)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(36, 32, 36, 64)
            gravity = Gravity.CENTER
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(previewView)
            addView(cancel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ))
            addView(hint, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ))
        }
        setContentView(root)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                val cameraProvider = future.get()
                if (isDestroyed || isFinishing) return@addListener
                provider = cameraProvider
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor, QrCodeAnalyzer { text ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
                            finish()
                        }
                    }
                })
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                Log.w("YapYapQrScan", "Could not open the camera for QR scanning", e)
                if (!isDestroyed && !isFinishing) {
                    Toast.makeText(this, getString(R.string.qr_scan_failed), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        provider?.let { runCatching { it.unbindAll() } }
        provider = null
        analysisExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TEXT = "org.yapyap.gui.platform.QR_TEXT"
    }
}
