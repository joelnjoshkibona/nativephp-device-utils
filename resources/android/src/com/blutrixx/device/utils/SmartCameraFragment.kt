package com.blutrixx.device.utils

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.camera2.Camera2Config
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.nativephp.mobile.utils.NativeActionCoordinator
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Unified camera fragment with three modes:
 *
 *  mode = "scan"    — ML Kit barcode/QR detection. No shutter button.
 *                      Default (multiple=false, autoClose=true): fires ScanResult
 *                      as soon as a code is read, then dismisses automatically.
 *                      multiple=false, autoClose=false: stops after the first
 *                      decode but shows a "Found: <value>" confirm/retry UI
 *                      instead of closing — fires ScanResult only once the user
 *                      taps "Use this code" (or keeps scanning via "Scan again").
 *                      multiple=true: keeps scanning indefinitely, accumulating
 *                      every distinct code found (deduped by value) in a live
 *                      on-screen list, until the user taps "Done" — fires
 *                      ScanResults (plural, an array) — autoClose is ignored,
 *                      manual close is the only option in this mode.
 *
 *  mode = "photo"   — Manual capture with a shutter button.
 *                      Fires PhotoCaptured { path, base64, width, height, size }.
 *
 *  mode = "gallery" — Skips the camera entirely and launches the system image
 *                      picker (SAF `ACTION_GET_CONTENT`, no runtime permission
 *                      needed). The picked image is decoded, downscaled, and
 *                      re-encoded through the exact same pipeline as "photo"
 *                      mode, so it fires the identical PhotoCaptured event —
 *                      callers don't need to know or care which mode produced it.
 *
 * All three modes fire CaptureCancelled when the user backs out (close button
 * or Android's Back for scan/photo, backing out of the system picker for gallery, or a denied
 * CAMERA permission for scan/photo).
 *
 * Android dependencies required in build.gradle:
 *   implementation "androidx.camera:camera-core:1.3.0"
 *   implementation "androidx.camera:camera-camera2:1.3.0"
 *   implementation "androidx.camera:camera-lifecycle:1.3.0"
 *   implementation "androidx.camera:camera-view:1.3.0"
 *   implementation "com.google.mlkit:barcode-scanning:17.2.0"
 */
class SmartCameraFragment : Fragment() {

    companion object {
        private const val TAG = "SmartCameraFragment"
        private const val CAMERA_PERMISSION = Manifest.permission.CAMERA
        private const val ARG_MODE       = "mode"
        private const val ARG_QUALITY    = "quality"
        private const val ARG_MULTIPLE   = "multiple"
        private const val ARG_AUTO_CLOSE = "autoClose"

        /** The longest side of the photo the page gets, in pixels. */
        private const val MAX_SIDE = 1280

        // dp
        private const val TOP_BAR = 64
        private const val BOTTOM_BAR = 124

        /**
         * @param multiple  scan mode only. false (default): stop after the first
         *                  decode. true: keep scanning, accumulate every distinct
         *                  code found (deduped by value) until the user taps Done —
         *                  autoClose is ignored/forced-false in this mode, since
         *                  manual close is the only option for a multi-scan session.
         * @param autoClose scan mode, single (multiple=false) only. true (default):
         *                  resolve and dismiss immediately on the first decode
         *                  (today's original behavior). false: stop scanning but
         *                  show a "Found: <value>" confirm/retry UI instead of
         *                  closing — the user taps "Use this code" to accept or
         *                  "Scan again" to keep looking.
         */
        fun newInstance(mode: String, quality: String, multiple: Boolean = false, autoClose: Boolean = true) = SmartCameraFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_MODE, mode)
                putString(ARG_QUALITY, quality)
                putBoolean(ARG_MULTIPLE, multiple)
                putBoolean(ARG_AUTO_CLOSE, autoClose)
            }
        }

        @Volatile private var cameraXConfigured = false

        /**
         * The only camera(s) CameraX is allowed to consider, app-wide, for
         * this app's entire process lifetime — see ensureCameraXConfigured()
         * below for why this can only be set ONCE and can't vary per capture
         * session. Explicit single source of truth: bindToLifecycle() in
         * startCamera() below always passes this exact value too, so there's
         * one place to change if this app's camera needs ever change.
         *
         * Defaults to back — every current use (QR/barcode scan, receipt
         * photo) is inherently a back-camera activity, and nothing in this
         * plugin has ever requested the front camera. If a genuine
         * front-camera need appears later (e.g. a worker selfie/ID-check
         * flow), this is the one place to change — but note that switching
         * to CameraSelector.DEFAULT_FRONT_CAMERA or a selector that allows
         * both directly trades back the ~5.7s front-camera-probe retry cost
         * this whole mechanism exists to eliminate on devices that don't
         * report a front camera correctly (see the failure mode documented
         * below). There is no way to make this a genuine per-call runtime
         * choice without paying that cost on every open, since
         * ProcessCameraProvider.configureInstance() is a one-shot,
         * process-lifetime setting, not a per-session one.
         */
        private val AVAILABLE_CAMERAS: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

        /**
         * Configure CameraX to only ever probe for AVAILABLE_CAMERAS, exactly
         * once, before the very first ProcessCameraProvider.getInstance()
         * call anywhere in the process — configureInstance() throws if
         * called after CameraX has already started initializing, so this
         * must win the race against both call sites below.
         *
         * Without this, CameraX's default CameraValidator ALSO probes for a
         * front camera on every cold start — this app never requests one
         * (see AVAILABLE_CAMERAS above) but CameraX doesn't know that ahead
         * of time. On at least one real test device that front-camera probe
         * failed outright (device reports zero LENS_FACING_FRONT cameras)
         * and CameraX retried ~11 times over ~5.7 seconds before giving up
         * and proceeding anyway — confirmed via logcat
         * ("CameraIdListIncorrectException: Expected camera missing from
         * device" / "Retry init" / "The device might underreport the amount
         * of the cameras") — a real, measured, avoidable cost paid on every
         * single camera open, not generic CameraX cold-start overhead.
         *
         * setAvailableCamerasLimiter tells CameraX up front which camera(s)
         * actually matter, so it never attempts that front-camera probe.
         *
         * Called from both SmartCameraFunctions.Warm (the normal path, well
         * before the user taps scan/photo) and here in startCamera() (safety
         * net in case a camera/scan is ever opened without a prior warm
         * call). Thread-safe via double-checked locking; configureInstance()
         * itself is a cheap synchronous call — it just records config for
         * the next getInstance(), no camera I/O happens here.
         */
        fun ensureCameraXConfigured(context: Context) {
            if (cameraXConfigured) return
            synchronized(this) {
                if (cameraXConfigured) return
                cameraXConfigured = true
                try {
                    ProcessCameraProvider.configureInstance(
                        CameraXConfig.Builder.fromConfig(Camera2Config.defaultConfig())
                            .setAvailableCamerasLimiter(AVAILABLE_CAMERAS)
                            .build()
                    )
                } catch (e: Exception) {
                    // Most likely cause: getInstance() already ran elsewhere before this
                    // call won the race — non-fatal, CameraX just uses its own defaults.
                    Log.w(TAG, "ensureCameraXConfigured: failed (CameraX may already be initializing)", e)
                }
            }
        }
    }

    private lateinit var previewView: PreviewView
    private lateinit var cameraExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null

    // ─── Scan-mode state ───────────────────────────────────────────────────
    // Single-result path (multiple=false): locks after the first decode so
    // later frames are ignored, regardless of autoClose.
    private var singleResultLocked = false
    private var pendingSingleResult: Pair<String, String>? = null

    // Multi-result path (multiple=true): every distinct value found so far,
    // insertion-ordered, deduped by value — re-scanning the same code is a
    // no-op, not a second entry.
    private val foundCodes = LinkedHashMap<String, String>()

    // Scan-mode views that need updating after the initial layout — null in
    // the modes/branches that don't use them.
    private var scanWindow: ScanWindow? = null
    private var scanHintView: TextView? = null
    private var confirmTextView: TextView? = null
    private var sheet: LinearLayout? = null
    private var foundCodesListContainer: LinearLayout? = null
    private var foundCodesScroll: ShortScroll? = null
    private var foundCountView: TextView? = null
    private var doneButton: TextView? = null

    private var shutter: ShutterButton? = null
    private var frozen: ImageView? = null
    private var flashButton: ImageButton? = null
    private var flashOn = false
    private var camera: Camera? = null

    /** What the screen changed outside itself, put back when it closes. */
    private var restoreHost: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else { Log.w(TAG, "Camera permission denied"); dispatchCancelled() }
    }

    // Fires on the main thread (ActivityResultRegistry contract). A null uri
    // means the user backed out of the picker with no selection.
    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            // Hop to the background executor for the read+decode — same
            // reasoning as capturePhoto(): keep bitmap work off the main
            // thread, then processAndDispatch() hops back for the WebView call.
            cameraExecutor.execute { loadAndDispatchBitmap(uri) }
        } else {
            dispatchCancelled()
        }
    }

    private val mode       get() = arguments?.getString(ARG_MODE,    "scan")  ?: "scan"
    private val quality    get() = arguments?.getString(ARG_QUALITY, "high")  ?: "high"
    private val multiple   get() = arguments?.getBoolean(ARG_MULTIPLE, false) ?: false
    private val autoClose  get() = arguments?.getBoolean(ARG_AUTO_CLOSE, true) ?: true

    // ─── View ────────────────────────────────────────────────────────────────

    private fun dp(value: Int) = CameraUi.dp(requireContext(), value.toFloat())

    private fun frame(w: Int, h: Int, gravity: Int = Gravity.TOP or Gravity.START) = FrameLayout.LayoutParams(w, h, gravity)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?): View {
        val context = requireContext()
        val root = FrameLayout(context).apply {
            setBackgroundColor(0xFF000000.toInt())
            layoutParams = ViewGroup.LayoutParams(FILL, FILL)
            // the page is still there behind the camera: without this a tap between the buttons reaches it
            isClickable = true
            ViewCompat.setAccessibilityPaneTitle(this, when (mode) { "scan" -> "Scan a code"; "gallery" -> "Gallery"; else -> "Camera" })
        }
        // everything but a full-screen picture stays clear of the status bar, the notch and the navigation bar
        val safe = FrameLayout(context)

        previewView = PreviewView(context)
        when (mode) {
            "scan" -> {
                root.addView(previewView, frame(FILL, FILL))
                buildScan(root, safe)
            }
            "gallery" -> buildGallery(safe)
            else -> buildPhoto(safe)
        }

        val bar = FrameLayout(context)
        bar.addView(
            CameraUi.iconButton(context, CameraUi.ICON_CLOSE, if (mode == "scan") "Close scanner" else "Close camera") { dispatchCancelled() },
            frame(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL),
        )
        if (mode == "scan") {
            bar.addView(
                CameraUi.text(context, 17f, medium = true).apply { text = if (multiple) "Scan codes" else "Scan a code" },
                frame(WRAP, WRAP, Gravity.CENTER),
            )
        }
        if (mode != "gallery") {
            // shown once the camera is open and says it has a flash
            flashButton = CameraUi.iconButton(context, CameraUi.ICON_FLASH_OFF, "") { setFlash(!flashOn) }.apply { visibility = View.GONE }
            bar.addView(flashButton, frame(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
        }
        safe.addView(bar, frame(FILL, dp(TOP_BAR), Gravity.TOP).apply { marginStart = dp(12); marginEnd = dp(12) })
        root.addView(safe, frame(FILL, FILL))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val edge = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            safe.setPadding(edge.left, edge.top, edge.right, edge.bottom)
            insets
        }
        if (saved == null) {
            root.alpha = 0f
            root.animate().alpha(1f).setDuration(160).start()
        }
        return root
    }

    /** The picture at the photo's own shape, the shutter below it. */
    private fun buildPhoto(safe: FrameLayout) {
        val context = requireContext()
        val picture = PhotoFrame(context)
        picture.addView(previewView, frame(FILL, FILL))
        val ring = FocusRing(context)
        picture.addView(ring)
        frozen = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        picture.addView(frozen, frame(FILL, FILL))
        // a middle of its own between the two bars: centred straight in the screen, the uneven margins would count twice
        val middle = FrameLayout(context)
        middle.addView(picture, frame(FILL, FILL, Gravity.CENTER))
        safe.addView(middle, frame(FILL, FILL).apply { topMargin = dp(TOP_BAR); bottomMargin = dp(BOTTOM_BAR) })
        listenForFocusAndZoom(ring)

        shutter = ShutterButton(context).apply {
            contentDescription = "Take photo"
            isEnabled = false // until the camera is open
            setOnClickListener { capturePhoto() }
        }
        val foot = FrameLayout(context)
        foot.addView(shutter, frame(dp(76), dp(76), Gravity.CENTER))
        safe.addView(foot, frame(FILL, dp(BOTTOM_BAR), Gravity.BOTTOM))
    }

    private fun buildGallery(safe: FrameLayout) {
        val context = requireContext()
        // The system picker covers this; it is seen for a moment before, and while the chosen picture is made smaller.
        safe.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(android.widget.ProgressBar(context).apply {
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(CameraUi.WHITE)
                }, LinearLayout.LayoutParams(dp(32), dp(32)))
                addView(CameraUi.text(context, 15f, CameraUi.SOFT).apply { text = "Opening gallery…" },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(16) })
            },
            frame(WRAP, WRAP, Gravity.CENTER),
        )
    }

    private fun buildScan(root: FrameLayout, safe: FrameLayout) {
        val context = requireContext()
        val window = ScanWindow(context)
        scanWindow = window
        root.addView(window, frame(FILL, FILL))

        val hint = CameraUi.text(context, 15f).apply {
            text = if (multiple) "Point the camera at each code" else "Point the camera at a QR code or barcode"
            gravity = Gravity.CENTER
            // on its own dark ground: a code is often on white paper, where bare white words cannot be read
            background = CameraUi.rounded(0x99000000.toInt(), dp(18).toFloat())
            setPadding(dp(16), dp(9), dp(16), dp(9))
        }
        scanHintView = hint
        root.addView(hint, frame(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { marginStart = dp(24); marginEnd = dp(24) })
        window.onPlaced = { hole -> hint.translationY = hole.bottom + dp(20) }

        when {
            multiple -> {
                // Multi-scan: a live list of the distinct codes found so far and a Done button, off until there is one.
                // No auto-close — see newInstance() docs.
                window.bottomRoom = dp(250)
                val count = CameraUi.text(context, 15f, medium = true).apply {
                    text = "No codes yet"
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                foundCountView = count
                val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                foundCodesListContainer = list
                val scroll = ShortScroll(context, dp(132)).apply { addView(list); visibility = View.GONE }
                foundCodesScroll = scroll
                val done = CameraUi.button(context, "Done", main = true) { finishMultiScan() }.apply { isEnabled = false; alpha = 0.4f }
                doneButton = done
                sheet(safe).apply {
                    addView(count, LinearLayout.LayoutParams(FILL, WRAP))
                    addView(scroll, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = dp(8) })
                    addView(done, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = dp(16) })
                }
            }
            !autoClose -> {
                // Single scan, manual close: the hint until the first decode, then a sheet with the code and two choices.
                val value = CameraUi.text(context, 17f, medium = true).apply {
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(0f, 1.15f)
                    accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                }
                confirmTextView = value
                sheet = sheet(safe).apply {
                    visibility = View.GONE
                    addView(CameraUi.text(context, 13f, CameraUi.SOFT).apply { text = "Code found" })
                    addView(value, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = dp(6) })
                    addView(LinearLayout(context).apply {
                        addView(CameraUi.button(context, "Scan again", main = false) { resumeScanning() }, LinearLayout.LayoutParams(0, WRAP, 1f))
                        addView(CameraUi.button(context, "Use this code", main = true) { confirmSingleResult() },
                            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(10) })
                    }, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = dp(18) })
                }
            }
        }
    }

    /** A dark card at the foot of the screen. */
    private fun sheet(safe: FrameLayout) = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        background = CameraUi.rounded(CameraUi.SHEET, dp(24).toFloat(), dp(1), CameraUi.LINE)
        setPadding(dp(18), dp(18), dp(18), dp(18))
        isClickable = true
        safe.addView(this, frame(FILL, WRAP, Gravity.BOTTOM).apply { marginStart = dp(12); marginEnd = dp(12); bottomMargin = dp(12) })
    }

    /** Tap the picture to focus there; pinch to zoom. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun listenForFocusAndZoom(ring: FocusRing) {
        val zoom = ScaleGestureDetector(requireContext(), object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val now = cam.cameraInfo.zoomState.value ?: return false
                cam.cameraControl.setZoomRatio((now.zoomRatio * detector.scaleFactor).coerceIn(now.minZoomRatio, now.maxZoomRatio))
                return true
            }
        })
        val tap = GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val cam = camera ?: return false
                ring.showAt(e.x, e.y)
                cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(previewView.meteringPointFactory.createPoint(e.x, e.y)).build())
                return true
            }
        })
        previewView.setOnTouchListener { _, e ->
            zoom.onTouchEvent(e)
            if (!zoom.isInProgress) tap.onTouchEvent(e)
            true
        }
    }

    /** Photo: the flash fires with the picture. Scan: the light stays on. */
    private fun setFlash(on: Boolean) {
        flashOn = on
        if (mode == "scan") camera?.cameraControl?.enableTorch(on)
        else imageCapture?.flashMode = if (on) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        flashButton?.apply {
            setImageDrawable(StrokeIcon(
                if (on) CameraUi.ICON_FLASH else CameraUi.ICON_FLASH_OFF, if (on) CameraUi.LIT else CameraUi.WHITE, dp(22),
            ))
            val name = if (mode == "scan") "Light" else "Flash"
            contentDescription = if (on) "$name is on. Turn off" else "$name is off. Turn on"
        }
    }

    /** White status bar icons over the black screen, and a screen reader that stays on the camera, until it closes. */
    private fun takeOverHost(root: View) {
        val window = activity?.window ?: return
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val status = bars.isAppearanceLightStatusBars
        val navigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        val parent = root.parent as? ViewGroup
        val behind = (0 until (parent?.childCount ?: 0)).map { parent!!.getChildAt(it) }.filter { it !== root }
            .map { it to it.importantForAccessibility }
        behind.forEach { (v, _) -> v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        restoreHost = {
            bars.isAppearanceLightStatusBars = status
            bars.isAppearanceLightNavigationBars = navigation
            behind.forEach { (v, was) -> v.importantForAccessibility = was }
        }
    }

    // ─── Lifecycle ───────────────────────────────────────────────────────────

    override fun onViewCreated(view: View, saved: Bundle?) {
        super.onViewCreated(view, saved)
        cameraExecutor = Executors.newSingleThreadExecutor()
        view.post { if (this.view === view) { takeOverHost(view); ViewCompat.requestApplyInsets(view) } }
        // Without this Android's Back only removes the screen, and the page waits for an answer that never comes
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = dispatchCancelled()
        })

        if (mode == "gallery") {
            // `saved` is not null when Android recreated this fragment after killing the app while the picker was open.
            // The picker's result is then handed to pickImageLauncher by Android itself; launching again would open a second picker.
            if (saved == null) pickImageLauncher.launch("image/*")
            return
        }

        if (ContextCompat.checkSelfPermission(requireContext(), CAMERA_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(CAMERA_PERMISSION)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        restoreHost?.invoke()
        restoreHost = null
        camera = null
        if (::cameraExecutor.isInitialized) cameraExecutor.shutdown()
    }

    // ─── Camera setup ────────────────────────────────────────────────────────

    private fun startCamera() {
        val jpegQuality = when (quality) { "low" -> 50; "medium" -> 75; else -> 95 }

        ensureCameraXConfigured(requireContext())
        ProcessCameraProvider.getInstance(requireContext()).addListener({
            if (view == null) return@addListener // closed while the camera was starting
            val provider = ProcessCameraProvider.getInstance(requireContext()).get()

            // the preview and the photo in the same shape, so nothing is kept that was not seen
            val shape = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
            val preview = Preview.Builder().apply { if (mode == "photo") setResolutionSelector(shape) }.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val useCases = mutableListOf<UseCase>(preview)

            if (mode == "photo") {
                imageCapture = ImageCapture.Builder()
                    .setJpegQuality(jpegQuality)
                    .setResolutionSelector(shape)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                useCases.add(imageCapture!!)
            } else {
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { ia ->
                        val scanner = BarcodeScanning.getClient()
                        ia.setAnalyzer(cameraExecutor) { proxy -> analyzeFrame(proxy, scanner) }
                    }
                useCases.add(analysis)
            }

            try {
                provider.unbindAll()
                val camera = provider.bindToLifecycle(viewLifecycleOwner, AVAILABLE_CAMERAS, *useCases.toTypedArray())
                this.camera = camera
                watchCamera(camera)
                shutter?.isEnabled = true
                if (camera.cameraInfo.hasFlashUnit()) { flashButton?.visibility = View.VISIBLE; setFlash(false) }
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                dispatchFailed(-1, "bind_failed")
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    /**
     * Binding succeeds even when Android then refuses to open the camera (disabled by policy, access restricted, in use by another
     * app, a fault); CameraX reports that afterwards through the camera state. Without this the person is left on a black screen
     * with a shutter that does nothing. A hard error ends the capture at once; "in use" is retried by CameraX, so it only counts as
     * failed if it is still an error after a few seconds.
     */
    private fun watchCamera(camera: Camera) {
        camera.cameraInfo.cameraState.observe(viewLifecycleOwner) { state ->
            val err = state.error ?: return@observe
            Log.w(TAG, "Camera error: code=${err.code} type=${err.type}")
            val soft = err.code == CameraState.ERROR_CAMERA_IN_USE || err.code == CameraState.ERROR_MAX_CAMERAS_IN_USE ||
                err.code == CameraState.ERROR_OTHER_RECOVERABLE_ERROR
            if (!soft || err.type == CameraState.ErrorType.CRITICAL) {
                dispatchFailed(err.code, reasonFor(err.code))
            } else {
                view?.postDelayed({
                    if (!isCameraFailed && camera.cameraInfo.cameraState.value?.error != null) dispatchFailed(err.code, reasonFor(err.code))
                }, 8000)
            }
        }
    }

    private fun reasonFor(code: Int): String = when (code) {
        CameraState.ERROR_CAMERA_DISABLED -> "camera_disabled"
        CameraState.ERROR_CAMERA_IN_USE -> "camera_in_use"
        CameraState.ERROR_MAX_CAMERAS_IN_USE -> "max_cameras_in_use"
        CameraState.ERROR_CAMERA_FATAL_ERROR -> "camera_fatal"
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "do_not_disturb"
        CameraState.ERROR_STREAM_CONFIG -> "stream_config"
        else -> "camera_error"
    }

    private var isCameraFailed = false

    /** CaptureFailed says why; CaptureCancelled follows so a listener that only knows it still stops waiting. Once only. */
    private fun dispatchFailed(code: Int, reason: String) {
        if (isCameraFailed) return
        isCameraFailed = true
        Log.e(TAG, "Camera could not be used: $reason ($code)")
        dispatch("Blutrixx\\DeviceUtils\\Events\\CaptureFailed", JSONObject().apply { put("code", code); put("reason", reason) })
        dispatchCancelled()
    }

    // ─── Scan mode ───────────────────────────────────────────────────────────

    @androidx.camera.core.ExperimentalGetImage
    private fun analyzeFrame(proxy: ImageProxy, scanner: com.google.mlkit.vision.barcode.BarcodeScanner) {
        val mediaImage = proxy.image
        if (mediaImage == null || (!multiple && singleResultLocked)) { proxy.close(); return }

        val image = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { barcodes ->
                if (barcodes.isEmpty()) return@addOnSuccessListener
                val barcode = barcodes.first()
                val value   = barcode.rawValue ?: return@addOnSuccessListener
                val format  = formatName(barcode.format)

                if (multiple) {
                    if (foundCodes.containsKey(value)) return@addOnSuccessListener
                    foundCodes[value] = format
                    Log.d(TAG, "Scanned (multi): $value ($format) — total ${foundCodes.size}")
                    activity?.runOnUiThread { refreshMultiScanUi() }
                } else {
                    if (singleResultLocked) return@addOnSuccessListener
                    singleResultLocked = true
                    Log.d(TAG, "Scanned: $value ($format)")
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (autoClose) {
                        dispatchScanResult(value, format)
                    } else {
                        pendingSingleResult = value to format
                        activity?.runOnUiThread { showSingleConfirmUi(value) }
                    }
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    // ─── Multi-scan UI/state ─────────────────────────────────────────────────

    private fun refreshMultiScanUi() {
        val list = foundCodesListContainer ?: return
        val context = context ?: return
        // newest first: the code just read is always in sight
        val (value, format) = foundCodes.entries.last()
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
            addView(ImageView(context).apply { setImageDrawable(StrokeIcon(CameraUi.ICON_CHECK, 0xFF34C759.toInt(), dp(18))) })
            addView(CameraUi.text(context, 15f).apply {
                text = value
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(10) })
            addView(CameraUi.text(context, 12f, CameraUi.SOFT).apply { text = format.replace('_', ' ') },
                LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(10) })
        }
        list.addView(row, 0)
        scanHintView?.visibility = View.GONE // it has done its work, and the list needs the room
        foundCodesScroll?.apply { visibility = View.VISIBLE; scrollTo(0, 0) }
        foundCountView?.text = if (foundCodes.size == 1) "1 code" else "${foundCodes.size} codes"
        doneButton?.apply { isEnabled = true; alpha = 1f }
        view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun finishMultiScan() {
        if (foundCodes.isEmpty()) return
        Log.d(TAG, "Multi-scan finished with ${foundCodes.size} code(s)")
        dispatchScanResults(foundCodes.map { it.key to it.value })
    }

    // ─── Single scan, manual-close UI/state ─────────────────────────────────

    private fun showSingleConfirmUi(value: String) {
        scanHintView?.visibility = View.GONE
        scanWindow?.found = true
        sheet?.apply {
            visibility = View.VISIBLE
            alpha = 0f
            translationY = dp(40).toFloat()
            animate().alpha(1f).translationY(0f).setDuration(200).start()
        }
        confirmTextView?.text = value
    }

    private fun confirmSingleResult() {
        val (value, format) = pendingSingleResult ?: return
        dispatchScanResult(value, format)
    }

    private fun resumeScanning() {
        pendingSingleResult = null
        singleResultLocked = false
        sheet?.visibility = View.GONE
        scanWindow?.found = false
        scanHintView?.visibility = View.VISIBLE
    }

    private fun formatName(format: Int): String = when (format) {
        Barcode.FORMAT_QR_CODE     -> "QR_CODE"
        Barcode.FORMAT_EAN_13      -> "EAN_13"
        Barcode.FORMAT_EAN_8       -> "EAN_8"
        Barcode.FORMAT_UPC_A       -> "UPC_A"
        Barcode.FORMAT_UPC_E       -> "UPC_E"
        Barcode.FORMAT_CODE_128    -> "CODE_128"
        Barcode.FORMAT_CODE_39     -> "CODE_39"
        Barcode.FORMAT_DATA_MATRIX -> "DATA_MATRIX"
        else                       -> "UNKNOWN"
    }

    // ─── Photo mode ──────────────────────────────────────────────────────────

    private fun capturePhoto() {
        val capture = imageCapture ?: return
        val button = shutter
        if (button?.busy == true) return // a second tap while the first photo is being kept
        button?.busy = true
        button?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        flashButton?.isEnabled = false
        val file = File(requireContext().cacheDir, "smart_camera_${System.currentTimeMillis()}.jpg")

        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            cameraExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    activity?.runOnUiThread { holdPicture() }
                    try {
                        val raw = decodeUpright { file.inputStream() }
                        processAndDispatch(raw, file.absolutePath)
                    } catch (e: Exception) {
                        Log.e(TAG, "Photo processing failed", e)
                        activity?.runOnUiThread { dispatchCancelled() }
                    }
                }
                override fun onError(e: ImageCaptureException) {
                    Log.e(TAG, "Image capture failed", e)
                    activity?.runOnUiThread { dispatchCancelled() }
                }
            }
        )
    }

    /** The picture stands still while the photo is kept, with a short blink, so it is plain that it was taken. */
    private fun holdPicture() {
        if (view == null) return
        frozen?.apply {
            setImageBitmap(previewView.bitmap ?: return)
            visibility = View.VISIBLE
            alpha = 0.25f
            animate().alpha(1f).setDuration(180).start()
        }
    }

    // ─── Gallery mode ────────────────────────────────────────────────────────

    /** Runs on cameraExecutor (background thread) — see pickImageLauncher. */
    private fun loadAndDispatchBitmap(uri: Uri) {
        try {
            val resolver = requireContext().contentResolver
            val raw = decodeUpright { resolver.openInputStream(uri) }
            processAndDispatch(raw, uri.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Gallery image processing failed", e)
            activity?.runOnUiThread { dispatchCancelled() }
        }
    }

    // ─── Shared: decode ──────────────────────────────────────────────────────

    /**
     * Many phones save a photo as the sensor saw it, with a note saying which way to turn it. The note is lost when the
     * photo is compressed again below, so the turn is made here; without it the photo ends up on its side. The picture
     * is read at a reduced size when it is far larger than needed, so a 50 megapixel photo does not use up the memory.
     */
    private fun decodeUpright(open: () -> java.io.InputStream?): Bitmap {
        fun <T> read(use: (java.io.InputStream) -> T): T = (open() ?: throw IllegalStateException("Failed to open image")).use(use)

        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read { BitmapFactory.decodeStream(it, null, size) }
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(size.outWidth, size.outHeight) / (inSampleSize * 2) >= MAX_SIDE) inSampleSize *= 2
        }
        val raw = read { BitmapFactory.decodeStream(it, null, options) } ?: throw IllegalStateException("Failed to decode image")

        val note = try {
            read { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL // a PNG has none
        }
        val turn = Matrix()
        when (note) {
            ExifInterface.ORIENTATION_ROTATE_90 -> turn.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> turn.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> turn.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> turn.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> turn.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { turn.postRotate(90f); turn.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { turn.postRotate(270f); turn.postScale(-1f, 1f) }
            else -> return raw
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, turn, true).also { if (it !== raw) raw.recycle() }
    }

    // ─── Shared: downscale + recompress + base64 + dispatch ────────────────────

    /**
     * Shared by "photo" (decoded from the just-captured file) and "gallery"
     * (decoded from the picked content:// URI) — both end up as a plain
     * in-memory Bitmap at this point, so from here on they're identical.
     *
     * Called from a background thread (cameraExecutor) in both cases; hops to
     * the main thread itself before dispatching, since dispatchEvent() calls
     * WebView.evaluateJavascript which requires it.
     */
    private fun processAndDispatch(raw: android.graphics.Bitmap, sourcePath: String) {
        // Downscale + recompress so the base64 payload stays small enough to
        // cross the WebView bridge reliably. Full-resolution images produce
        // multi-MB base64 that breaks evaluateJavascript injection, so the
        // PhotoCaptured event never reaches JS and capture appears to do nothing.
        val maxDim = MAX_SIDE
        val scale  = maxDim.toFloat() / maxOf(raw.width, raw.height)
        val bmp = if (scale < 1f)
            android.graphics.Bitmap.createScaledBitmap(
                raw, (raw.width * scale).toInt(), (raw.height * scale).toInt(), true)
        else raw

        val jpegQuality = when (quality) { "low" -> 50; "high" -> 85; else -> 70 }
        val stream = java.io.ByteArrayOutputStream()
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, jpegQuality, stream)
        val outBytes = stream.toByteArray()

        val b64 = Base64.encodeToString(outBytes, Base64.NO_WRAP)
        val w = bmp.width; val h = bmp.height; val sz = outBytes.size

        if (bmp !== raw) bmp.recycle()
        raw.recycle()

        // Written before the event is sent: if the page never receives it (app killed, page still loading), the photo
        // waits here for SmartCamera.Pending / Take. The page confirms with Ack once it has used the photo.
        val id = context?.applicationContext?.let { PendingPhotos.save(it, outBytes, w, h) }

        activity?.runOnUiThread { dispatchPhotoResult(sourcePath, b64, w, h, sz, id) }
    }

    // ─── Event dispatch ──────────────────────────────────────────────────────

    private fun dispatchScanResult(value: String, format: String) {
        dispatch("Blutrixx\\DeviceUtils\\Events\\ScanResult", JSONObject().apply {
            put("value", value); put("format", format)
        })
        dismiss()
    }

    private fun dispatchScanResults(results: List<Pair<String, String>>) {
        dispatch("Blutrixx\\DeviceUtils\\Events\\ScanResults", JSONObject().apply {
            put("results", org.json.JSONArray().apply {
                results.forEach { (value, format) ->
                    put(JSONObject().apply { put("value", value); put("format", format) })
                }
            })
        })
        dismiss()
    }

    private fun dispatchPhotoResult(path: String, base64: String, width: Int, height: Int, size: Int, id: String?) {
        dispatch("Blutrixx\\DeviceUtils\\Events\\PhotoCaptured", JSONObject().apply {
            put("path", path); put("base64", base64)
            put("width", width); put("height", height); put("size", size)
            if (id != null) put("id", id)
        })
        dismiss()
    }

    private fun dispatchCancelled() {
        dispatch("Blutrixx\\DeviceUtils\\Events\\CaptureCancelled", JSONObject())
        dismiss()
    }

    private fun dispatch(event: String, payload: JSONObject) {
        val host = activity ?: return
        NativeActionCoordinator.dispatchEvent(host, event, payload.toString())
    }

    private fun dismiss() {
        activity?.runOnUiThread {
            try {
                // commitNowAllowingStateLoss executes synchronously so that a subsequent
                // Open call on the same UI-thread frame sees findFragmentByTag == null
                // immediately, instead of finding a stale fragment from a still-pending
                // commitAllowingStateLoss message in the Looper queue.
                parentFragmentManager.beginTransaction()
                    .remove(this)
                    .commitNowAllowingStateLoss()
                parentFragmentManager.popBackStack(
                    "nativephp_smart_camera",
                    androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE
                )
            } catch (e: Exception) {
                Log.w(TAG, "dismiss: fragment already detached or state lost", e)
            }
        }
    }
}
