package com.sharely.share.ui.scanner

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import com.sharely.share.R
import com.sharely.share.databinding.ActivityScannerBinding
import com.sharely.share.ui.view.enterSections
import com.sharely.share.ui.view.onBouncyClick
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ScannerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityScannerBinding
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val resultPending = AtomicBoolean()
    private val invalidShown = AtomicBoolean()
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var starting = false
    private var unavailable = false
    private var streaming = false
    private var changingTorch = false
    private var requestedPermission = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showCameraPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        binding = ActivityScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.cameraFrame.clipToOutline = true
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        binding.root.requestApplyInsets()

        binding.backButton.onBouncyClick(::finish)
        binding.torchButton.onBouncyClick(::toggleTorch)
        binding.permissionActionButton.onBouncyClick(::handlePermissionAction)
        binding.previewView.previewStreamState.observe(this) { state ->
            if (camera != null && !isFinishing) renderPreview(state == PreviewView.StreamState.STREAMING)
        }
        binding.scannerSections.enterSections()

        requestedPermission = savedInstanceState?.getBoolean(STATE_PERMISSION_REQUESTED) ?: false
        if (!hasCameraPermission()) {
            if (requestedPermission) showCameraPermission() else requestCamera()
        }
    }

    override fun onResume() {
        super.onResume()
        if (hasCameraPermission()) startCamera()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PERMISSION_REQUESTED, requestedPermission)
    }

    override fun onDestroy() {
        releaseCamera()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun releaseCamera() {
        analysis?.clearAnalyzer()
        try {
            provider?.unbind(*listOfNotNull(preview, analysis).toTypedArray())
        } catch (error: RuntimeException) {
            Log.w("ShareLyScanner", "Could not unbind the camera", error)
        } finally {
            provider = null
            camera = null
            preview = null
            analysis = null
        }
    }

    private fun configureSystemBars() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val background = getColor(R.color.color_background)
        val status = if (dark) SystemBarStyle.dark(background) else SystemBarStyle.light(background, Color.BLACK)
        val navigation = if (Build.VERSION.SDK_INT < 26 && !dark) SystemBarStyle.dark(Color.BLACK) else status
        enableEdgeToEdge(statusBarStyle = status, navigationBarStyle = navigation)
    }

    private fun hasCameraPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    private fun requestCamera() {
        requestedPermission = true
        cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun handlePermissionAction() {
        when {
            unavailable -> finish()
            hasCameraPermission() -> startCamera()
            !requestedPermission || shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) -> requestCamera()
            else -> {
                val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                try {
                    startActivity(settings)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.scanner_permission_settings_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showCameraPermission() {
        val settingsNeeded = requestedPermission && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        showCameraNotice(
            R.string.scanner_status_permission,
            R.string.scanner_permission_title,
            if (settingsNeeded) R.string.scanner_permission_settings_body else R.string.scanner_permission_body,
            if (settingsNeeded) R.string.scanner_open_settings else R.string.scanner_allow_camera,
        )
    }

    private fun startCamera() {
        if (starting || camera != null || unavailable || isFinishing) return
        starting = true
        renderPreview(false)
        val cameraProvider = ProcessCameraProvider.getInstance(this)
        cameraProvider.addListener({
            starting = false
            if (isFinishing || isDestroyed) return@addListener
            if (!hasCameraPermission()) return@addListener showCameraPermission()
            try {
                bindCamera(cameraProvider.get())
            } catch (error: Exception) {
                Log.w("ShareLyScanner", "Could not start the camera", error)
                releaseCamera()
                unavailable = true
                showCameraNotice(
                    R.string.scanner_status_unavailable, R.string.scanner_unavailable_title,
                    R.string.scanner_unavailable_body, R.string.scanner_back,
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera(cameraProvider: ProcessCameraProvider) {
        val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val previewUseCase = Preview.Builder().build().apply {
            surfaceProvider = binding.previewView.surfaceProvider
        }
        val analysisUseCase = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build().apply { setAnalyzer(cameraExecutor, QrFrameAnalyzer(::onDecoded)) }
        provider = cameraProvider
        preview = previewUseCase
        analysis = analysisUseCase
        camera = cameraProvider.bindToLifecycle(this, selector, previewUseCase, analysisUseCase).also { bound ->
            bound.cameraInfo.torchState.observe(this) { renderTorch() }
        }
        renderPreview(binding.previewView.previewStreamState.value == PreviewView.StreamState.STREAMING)
    }

    private fun renderPreview(ready: Boolean) {
        streaming = ready
        binding.cameraLoadingPanel.isVisible = !ready
        binding.permissionPanel.isVisible = false
        binding.scannerOverlay.isVisible = ready
        renderTorch()
    }

    private fun showCameraNotice(@StringRes status: Int, @StringRes title: Int, @StringRes reason: Int, @StringRes action: Int) {
        streaming = false
        binding.scannerOverlay.isVisible = false
        binding.cameraLoadingPanel.isVisible = false
        binding.permissionPanel.isVisible = true
        binding.permissionTitle.setText(title)
        binding.permissionMessage.setText(reason)
        binding.permissionActionButton.setText(action)
        binding.torchButton.isVisible = false
        setStatus(status)
    }

    private fun toggleTorch() {
        val bound = camera ?: return
        if (!streaming || changingTorch) return
        changingTorch = true
        renderTorch()
        val change = bound.cameraControl.enableTorch(bound.cameraInfo.torchState.value != TorchState.ON)
        change.addListener({
            if (isFinishing || isDestroyed) return@addListener
            changingTorch = false
            try {
                change.get()
            } catch (_: Exception) {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    Toast.makeText(this, R.string.scanner_torch_unavailable, Toast.LENGTH_SHORT).show()
                }
            }
            renderTorch()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun renderTorch() = with(binding.torchButton) {
        val info = camera?.cameraInfo
        val on = streaming && info?.torchState?.value == TorchState.ON
        isVisible = streaming && info?.hasFlashUnit() == true
        isEnabled = !changingTorch
        setBackgroundResource(if (on) R.drawable.bg_button_primary else R.drawable.bg_button_secondary)
        imageTintList = ColorStateList.valueOf(getColor(if (on) R.color.color_on_primary else R.color.color_text_primary))
        contentDescription = getString(if (on) R.string.scanner_torch_off else R.string.scanner_torch)
        setStatus(when {
            on -> R.string.scanner_status_torch
            streaming -> R.string.scanner_status_ready
            else -> R.string.scanner_status_starting
        })
    }

    private fun setStatus(@StringRes label: Int) = with(binding.scannerStatusPill) {
        setText(label)
        val color = getColor(if (streaming) R.color.color_primary else R.color.color_text_secondary)
        TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(color))
    }

    private fun onDecoded(text: String) {
        if (resultPending.get()) return
        val url = ScannerUrlValidator.parseLocalShareUrl(text)
        if (url == null) {
            if (invalidShown.compareAndSet(false, true)) runOnUiThread {
                if (!isFinishing && !isDestroyed) binding.scannerFeedback.setText(R.string.scanner_invalid_qr)
            }
            return
        }
        if (!resultPending.compareAndSet(false, true)) return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                resultPending.set(false)
                return@runOnUiThread
            }
            analysis?.clearAnalyzer()
            openDashboard(Uri.parse(url))
            finish()
        }
    }

    private fun openDashboard(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val tabsPackage = CustomTabsClient.getPackageName(this, null)
        if (tabsPackage != null) {
            val surface = getColor(R.color.color_surface)
            val colors = CustomTabColorSchemeParams.Builder().setToolbarColor(surface).setNavigationBarColor(surface).build()
            val tabs = CustomTabsIntent.Builder().setDefaultColorSchemeParams(colors).setShowTitle(true).build()
            tabs.intent.setPackage(tabsPackage)
            if (launchBrowser { tabs.launchUrl(this, uri) }) return
        }
        if (view.resolveActivity(packageManager) == null ||
            !launchBrowser { startActivity(Intent.createChooser(view, getString(R.string.scanner_open_with))) }
        ) {
            Toast.makeText(this, R.string.scanner_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private inline fun launchBrowser(launch: () -> Unit): Boolean = try {
        launch()
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private companion object {
        const val STATE_PERMISSION_REQUESTED = "permission_requested"
    }
}
