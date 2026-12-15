package com.debug.camerarawdebug

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import org.opencv.android.OpenCVLoader
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Camera RAW Debug v0.13
 * Tujuan: menangkap RAW_SENSOR (.DNG) dari lensa ultrawide OnePlus 8 + log diagnosis
 * untuk membedakan glitch garis vertikal akibat hardware vs buffer/stride.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "CamRawDebug"
        const val APP_VERSION = "v0.17.5"
        const val REQ_CAMERA = 100
        const val OUT_DIR = "Download/CameraRawDebug/"
    }

    private data class Candidate(
        val logicalId: String,
        val physicalId: String?,
        val chars: CameraCharacteristics,
        val eqFocal: Float,
        val rawSizes: List<Size>
    ) {
        val label: String
            get() = if (physicalId == null) "id=$logicalId" else "logical=$logicalId/physical=$physicalId"
        val hasRaw: Boolean get() = rawSizes.isNotEmpty()
    }

    // ---------- UI ----------
    private lateinit var statusView: TextView
    private lateinit var textureView: TextureView
    private lateinit var logView: TextView
    private lateinit var proLogPanel: LinearLayout
    private lateinit var proLogView: TextView
    private lateinit var proLogScroll: ScrollView
    private lateinit var scroll: ScrollView
    private lateinit var btnCamera: Button
    private lateinit var btnPreview: Button
    private lateinit var btnMode: Button
    private lateinit var btnFormat: Button
    private lateinit var btnAuto: Button

    // ---------- Camera2 ----------
    private lateinit var cameraManager: CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private val executor = Executor { r -> bgHandler?.post(r) }

    private val candidates = ArrayList<Candidate>()
    private var selectedIndex = 0
    private var previewEnabled = true

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null

    private val pendingImages = HashMap<Long, Image>()
    private val pendingResults = HashMap<Long, TotalCaptureResult>()

    // ---------- Log ----------
    private val logBuf = StringBuilder()
    private val logLock = Any()
    private var logFile: File? = null

    private fun f1(v: Number) = String.format(Locale.US, "%.1f", v.toDouble())
    private fun f2(v: Number) = String.format(Locale.US, "%.2f", v.toDouble())
    private fun f1s(v: Number) = String.format(Locale.US, "%+.1f", v.toDouble())

    private fun ts(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    private fun log(msg: String) {
        val line = "${ts()} $msg"
        Log.i(TAG, msg)
        synchronized(logLock) {
            logBuf.append(line).append('\n')
            try {
                logFile?.appendText(line + "\n")
            } catch (_: Throwable) {
            }
        }
        runOnUiThread { refreshLogView() }
    }

    private fun stack(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }

    private fun logE(msg: String, t: Throwable) {
        Log.e(TAG, msg, t)
        log("ERROR: $msg -> ${t.javaClass.simpleName}: ${t.message}\n${stack(t)}")
    }

    private fun refreshLogView() {
        if (!::logView.isInitialized) return
        val text = synchronized(logLock) { logBuf.toString() }
        logView.text = if (text.length > 12000) text.takeLast(12000) else text
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        if (::proLogPanel.isInitialized && proLogPanel.visibility == View.VISIBLE) {
            proLogView.text = if (text.length > 30000) text.takeLast(30000) else text
            proLogScroll.post { proLogScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    // =====================================================================
    // Lifecycle
    // =====================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val dir = getExternalFilesDir(null) ?: filesDir
        logFile = File(dir, "camera_debug.log")

        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                log("FATAL uncaught exception di thread ${t.name}: ${stack(e)}")
                saveLogToDownloads()
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(t, e)
        }

        buildUi()
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager

        log("Camera RAW Debug $APP_VERSION")
        log("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        log("Build: ${Build.DISPLAY}")
        log("Log internal: ${logFile?.absolutePath}")
        log("OpenCV (merge di aplikasi): ${if (cvReady) "siap" else "GAGAL dimuat; merge nonaktif, frame asli selalu disimpan"}")
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (candidates.isEmpty()) enumerateCameras()
        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        if (textureView.isAvailable) openSelectedCamera()
    }

    override fun onPause() {
        autoActive = false
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                log("Izin kamera diberikan (kamera dibuka di onResume)")
            } else {
                log("ERROR: izin kamera ditolak. Aktifkan manual di Pengaturan > Aplikasi.")
            }
        }
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun startBackgroundThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("CameraBg").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(1000)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    // =====================================================================
    // UI: layout XML (res/layout/activity_main.xml) + dua menu utama
    // =====================================================================
    private enum class UiMode { DEBUG, PRO }
    private enum class ProSave { PNG, LINEAR_DNG, RAW_DNG, JPEG }

    private var uiMode = UiMode.DEBUG
    private var proSave = ProSave.PNG
    private var debugFormat = ImageFormat.YUV_420_888
    private var debugPreview = true
    private var debugCaptureMode = 0
    private var previewSizeInUse: Size? = null

    private lateinit var rootView: FrameLayout
    private lateinit var navBar: LinearLayout
    private lateinit var navDebug: Button
    private lateinit var navPro: Button
    private lateinit var debugPanel: LinearLayout
    private lateinit var proPanel: LinearLayout

    private fun buildUi() {
        setContentView(R.layout.activity_main)
        rootView = findViewById(R.id.root)
        textureView = findViewById(R.id.textureView)
        navBar = findViewById(R.id.navBar)
        navDebug = findViewById(R.id.navDebug)
        navPro = findViewById(R.id.navPro)
        debugPanel = findViewById(R.id.debugPanel)
        proPanel = findViewById(R.id.proPanel)
        statusView = findViewById(R.id.statusView)
        logView = findViewById(R.id.logView)
        cvReady = try { OpenCVLoader.initLocal() } catch (t: Throwable) { false }
        scroll = findViewById(R.id.logScroll)
        proLogPanel = findViewById(R.id.proLogPanel)
        proLogView = findViewById(R.id.proLogView)
        proLogScroll = findViewById(R.id.proLogScroll)
        btnCamera = findViewById(R.id.btnCamera)
        btnPreview = findViewById(R.id.btnPreview)
        btnMode = findViewById(R.id.btnMode)
        btnFormat = findViewById(R.id.btnFormat)
        btnAuto = findViewById(R.id.btnAuto)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (hasCameraPermission() && bgHandler != null) openSelectedCamera()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }

        navDebug.setOnClickListener { setUiMode(UiMode.DEBUG) }
        navPro.setOnClickListener { setUiMode(UiMode.PRO) }

        // --- Menu 1 (debug) ---
        btnCamera.setOnClickListener { cycleCamera() }
        btnPreview.setOnClickListener { togglePreview() }
        findViewById<Button>(R.id.btnCapture).setOnClickListener { captureRaw() }
        findViewById<Button>(R.id.btnSaveLog).setOnClickListener {
            val uri = saveLogToDownloads()
            Toast.makeText(this, if (uri != null) "Log disimpan di $OUT_DIR" else "Gagal simpan log", Toast.LENGTH_SHORT).show()
        }
        // --- Log di menu Pro (v0.14.1) ---
        findViewById<Button>(R.id.btnProLog).setOnClickListener {
            proLogPanel.visibility = if (proLogPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshLogView()
        }
        findViewById<Button>(R.id.btnLogClose).setOnClickListener { proLogPanel.visibility = View.GONE }
        findViewById<Button>(R.id.btnLogSave).setOnClickListener {
            val uri = saveLogToDownloads()
            Toast.makeText(this, if (uri != null) "Log disimpan di $OUT_DIR" else "Gagal simpan log", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnLogCopy).setOnClickListener {
            val text = synchronized(logLock) { logBuf.toString() }
            val cut = if (text.length > 60000) text.takeLast(60000) else text
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("camera_debug.log", cut))
            Toast.makeText(this, "Log disalin (${cut.length} karakter)", Toast.LENGTH_SHORT).show()
        }
        btnMode.setOnClickListener { cycleMode() }
        btnFormat.setOnClickListener { cycleFormat() }
        btnAuto.setOnClickListener { runAutoTest() }

        val screenH = resources.displayMetrics.heightPixels
        debugPanel.layoutParams.height = (screenH * 0.55f).toInt()
        proPanel.layoutParams.height = (screenH * 0.50f).toInt()

        initOpMode()
        bindProControls()
        applyModeVisibility()
        rootView.post { updateViewfinderLayout() }
    }

    private fun applyModeVisibility() {
        val dbg = uiMode == UiMode.DEBUG
        debugPanel.visibility = if (dbg) View.VISIBLE else View.GONE
        proPanel.visibility = if (dbg) View.GONE else View.VISIBLE
        if (::proLogPanel.isInitialized && dbg) proLogPanel.visibility = View.GONE
        navDebug.alpha = if (dbg) 1f else 0.45f
        navPro.alpha = if (dbg) 0.45f else 1f
    }

    /** Ganti menu utama. Format & preview tiap menu diingat terpisah. */
    private fun setUiMode(m: UiMode) {
        if (m == uiMode) return
        autoActive = false
        if (uiMode == UiMode.DEBUG) {
            debugFormat = selectedFormat
            debugPreview = previewEnabled
            debugCaptureMode = captureMode
        }
        uiMode = m
        if (m == UiMode.PRO) {
            previewEnabled = true
            captureMode = 0
            wantShot = false
            selectedFormat = proRequiredFormat()
        } else {
            previewEnabled = debugPreview
            captureMode = debugCaptureMode
            selectedFormat = debugFormat
        }
        log("Menu -> $m")
        applyModeVisibility()
        updateViewfinderLayout()
        updateUi()
        openSelectedCamera()
    }

    /** Viewfinder dengan rasio asli (tanpa distorsi): penuh lebar layar di Pro, di atas panel log di Debug. */
    private fun updateViewfinderLayout() {
        val rw = rootView.width
        val rh = rootView.height
        if (rw == 0 || rh == 0) {
            rootView.post { updateViewfinderLayout() }
            return
        }
        val top = navBar.height
        val reserved = if (uiMode == UiMode.DEBUG) debugPanel.layoutParams.height else 0
        val availH = max(rh - top - reserved, 1)
        val so = candidates.getOrNull(selectedIndex)?.chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val ps = previewSizeInUse
        val aspect: Float = if (ps == null) 0.75f
        else if (so % 180 == 90) ps.height.toFloat() / ps.width
        else ps.width.toFloat() / ps.height
        var vw = rw
        var vh = (vw / aspect).toInt()
        if (vh > availH) {
            vh = availH
            vw = (vh * aspect).toInt()
        }
        val lp = FrameLayout.LayoutParams(vw, vh, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        lp.topMargin = top
        textureView.layoutParams = lp
    }

    private fun updateUi() {
        runOnUiThread {
            btnMode.text = "Mode ${modeNames[captureMode].substringBefore(':')}"
            btnFormat.text = fmtName(selectedFormat)
            if (candidates.isEmpty()) {
                statusView.text = "$APP_VERSION | tidak ada kamera belakang"
                return@runOnUiThread
            }
            val c = candidates[selectedIndex]
            statusView.text = "$APP_VERSION | ${selectedIndex + 1}/${candidates.size} ${c.label} | eq~${f1(c.eqFocal)}mm | RAW=${c.hasRaw} | ${fmtName(selectedFormat)} | ${modeNames[captureMode]}"
            btnCamera.text = "Kamera ${selectedIndex + 1}/${candidates.size}"
            btnPreview.text = if (previewEnabled) "Preview: ON" else "Preview: OFF"
            refreshProInfo()
        }
    }

    private fun cycleCamera() {
        if (candidates.isEmpty()) return
        selectedIndex = (selectedIndex + 1) % candidates.size
        openSelectedCamera()
    }

    private fun togglePreview() {
        previewEnabled = !previewEnabled
        log("Preview ${if (previewEnabled) "ON" else "OFF (sesi RAW saja)"}")
        openSelectedCamera()
    }

    // =====================================================================
    // Enumerasi kamera + pelacakan ID ultrawide
    // =====================================================================
    private fun capName(i: Int) = when (i) {
        0 -> "BACKWARD_COMPATIBLE"; 1 -> "MANUAL_SENSOR"; 2 -> "MANUAL_POST_PROCESSING"
        3 -> "RAW"; 4 -> "PRIVATE_REPROCESSING"; 5 -> "READ_SENSOR_SETTINGS"
        6 -> "BURST_CAPTURE"; 7 -> "YUV_REPROCESSING"; 8 -> "DEPTH_OUTPUT"
        9 -> "CONSTRAINED_HIGH_SPEED_VIDEO"; 10 -> "MOTION_TRACKING"
        11 -> "LOGICAL_MULTI_CAMERA"; 12 -> "MONOCHROME"
        else -> "UNKNOWN($i)"
    }

    private fun levelName(i: Int?) = when (i) {
        0 -> "LIMITED"; 1 -> "FULL"; 2 -> "LEGACY"; 3 -> "LEVEL_3"; 4 -> "EXTERNAL"
        else -> "?"
    }

    private fun cfaName(i: Int?) = when (i) {
        0 -> "RGGB"; 1 -> "GRBG"; 2 -> "GBRG"; 3 -> "BGGR"; 4 -> "RGB"
        else -> "?"
    }

    private fun dumpCharacteristics(tag: String, c: CameraCharacteristics) {
        try {
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                else -> "?"
            }
            val rawSizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString { "${it.width}x${it.height}" } ?: "-"
            val sb = StringBuilder("--- $tag ---\n")
            sb.append("  facing=$facing hwLevel=${levelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}")
            sb.append(" sensorOrientation=${c.get(CameraCharacteristics.SENSOR_ORIENTATION)}\n")
            sb.append("  capabilities=${caps?.joinToString { capName(it) } ?: "-"}\n")
            sb.append("  physicalIds=${c.physicalCameraIds}\n")
            sb.append("  focalLengths=${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString()}")
            sb.append(" apertures=${c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.joinToString()}\n")
            sb.append("  sensorPhysicalSize(mm)=${c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)}\n")
            sb.append("  pixelArray=${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)}")
            sb.append(" activeArray=${c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}")
            sb.append(" preCorrActive=${c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)}\n")
            sb.append("  CFA=${cfaName(c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))}")
            sb.append(" whiteLevel=${c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)}")
            sb.append(" blackLevel=${c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)}\n")
            sb.append("  RAW_SENSOR sizes=$rawSizes")
            val fm = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (fm != null) {
                sb.append("\n  semua format output: " + fm.outputFormats.joinToString { f ->
                    val sz = fm.getOutputSizes(f)
                    val mx = sz?.maxByOrNull { it.width.toLong() * it.height }
                    "${fmtName(f)}(${sz?.size ?: 0}${if (mx != null) " maks ${mx.width}x${mx.height}" else ""})"
                })
            }
            if (fm != null) {
                sb.append("\n  ukuran high-res (di luar daftar normal): " + fm.outputFormats.joinToString { f ->
                    val hs = fm.getHighResolutionOutputSizes(f)
                    val mx = hs?.maxByOrNull { it.width.toLong() * it.height }
                    "${fmtName(f)}(${hs?.size ?: 0}${if (mx != null) " maks ${mx.width}x${mx.height}" else ""})"
                })
            }
            log(sb.toString())
        } catch (t: Throwable) {
            logE("dumpCharacteristics($tag)", t)
        }
    }

    private fun makeCandidate(logicalId: String, physicalId: String?, c: CameraCharacteristics): Candidate {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
        val sz = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val diag = if (sz != null) sqrt(sz.width * sz.width + sz.height * sz.height) else 0f
        val eq = if (focal > 0f && diag > 0f) focal * 43.27f / diag else 999f
        val raw = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()
        return Candidate(logicalId, physicalId, c, eq, raw)
    }

    private fun enumerateCameras() {
        candidates.clear()
        try {
            val ids = cameraManager.cameraIdList
            log("cameraIdList = ${ids.joinToString()}")
            for (id in ids) {
                val c = try {
                    cameraManager.getCameraCharacteristics(id)
                } catch (t: Throwable) {
                    logE("getCameraCharacteristics($id) gagal", t); continue
                }
                dumpCharacteristics("id=$id", c)
                val back = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                if (back) candidates.add(makeCandidate(id, null, c))

                // Kamera fisik di balik logical multi-camera (sering tidak muncul di cameraIdList)
                for (pid in c.physicalCameraIds) {
                    if (pid in ids) continue
                    val pc = try {
                        cameraManager.getCameraCharacteristics(pid)
                    } catch (t: Throwable) {
                        logE("getCameraCharacteristics(physical $pid) gagal", t); continue
                    }
                    dumpCharacteristics("logical=$id physical=$pid", pc)
                    if (back) candidates.add(makeCandidate(id, pid, pc))
                }
            }
        } catch (e: CameraAccessException) {
            logE("enumerateCameras: CameraAccessException reason=${e.reason}", e)
        } catch (t: Throwable) {
            logE("enumerateCameras", t)
        }

        // Urutkan dari focal-length ekuivalen terkecil (= paling lebar = ultrawide)
        candidates.sortBy { it.eqFocal }
        log("Kandidat kamera belakang (urut dari terlebar):")
        candidates.forEachIndexed { i, c ->
            log("  [$i] ${c.label} eq~${f1(c.eqFocal)}mm RAW=${c.hasRaw}")
        }
        val uw = candidates.indexOfFirst { it.hasRaw }.let { if (it >= 0) it else 0 }
        selectedIndex = uw
        if (candidates.isNotEmpty()) {
            val c = candidates[uw]
            log("Kamera terlebar terpilih otomatis: ${c.label} (eq~${f1(c.eqFocal)}mm)")
            if (!c.hasRaw) log("PERINGATAN: kamera ini TIDAK mengiklankan RAW_SENSOR (umum pada Sony Xperia dan sebagian perangkat lain). Gunakan YUV/JPEG.")
        } else {
            log("ERROR: tidak ada kamera belakang ditemukan")
        }
        updateUi()
    }

    // =====================================================================
    // Buka kamera + sesi
    // =====================================================================
    private fun cameraErrorName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "ERROR_CAMERA_IN_USE"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "ERROR_MAX_CAMERAS_IN_USE"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "ERROR_CAMERA_DISABLED"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "ERROR_CAMERA_DEVICE"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "ERROR_CAMERA_SERVICE"
        else -> "UNKNOWN($e)"
    }

    private fun openSelectedCamera() {
        if (candidates.isEmpty()) {
            log("Tidak ada kandidat kamera"); return
        }
        if (!hasCameraPermission()) return
        closeCamera()
        val cand = candidates[selectedIndex]
        val av = availableFormats(cand)
        if (av.isNotEmpty() && selectedFormat !in av) {
            selectedFormat = av[0]
            log("Format dialihkan ke ${fmtName(selectedFormat)} (format sebelumnya tidak ada di kamera ini)")
        }
        failCount = 0
        loadRanges(cand.chars)
        runOnUiThread { syncProControls() }
        updateUi()
        log("=== Membuka ${cand.label} (eq~${f1(cand.eqFocal)}mm, RAW=${cand.hasRaw}) ===")
        try {
            cameraManager.openCamera(cand.logicalId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    log("Kamera ${camera.id} terbuka")
                    cameraDevice = camera
                    createSession(cand)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    log("Kamera ${camera.id} terputus (onDisconnected)")
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    log("ERROR: kamera ${camera.id} error=${cameraErrorName(error)}")
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onClosed(camera: CameraDevice) {
                    log("Kamera ${camera.id} ditutup")
                }
            }, bgHandler)
        } catch (e: CameraAccessException) {
            logE("openCamera CameraAccessException reason=${e.reason}", e)
        } catch (e: SecurityException) {
            logE("openCamera SecurityException (izin?)", e)
        } catch (t: Throwable) {
            logE("openCamera", t)
        }
    }

    private fun choosePreviewSize(cand: Candidate, rawSize: Size): Size {
        val map = cand.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: return Size(1280, 720)
        val ratio = rawSize.width.toFloat() / rawSize.height
        return sizes
            .filter { it.width <= 1920 && it.height <= 1440 && abs(it.width.toFloat() / it.height - ratio) < 0.02f }
            .maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    private fun createSession(cand: Candidate) {
        val device = cameraDevice ?: return
        try {
            val fmt = selectedFormat
            val fsizes = sizesFor(cand.chars, fmt)
            val rawSize = chooseStillSize(fsizes)
            if (rawSize == null) {
                log("ERROR: ${cand.label} tidak punya ukuran untuk format ${fmtName(fmt)}. Ganti format/kamera.")
                return
            }
            log("Format ${fmtName(fmt)} ukuran ${rawSize.width}x${rawSize.height}")

            rawReader?.close()
            val reader = ImageReader.newInstance(rawSize.width, rawSize.height, fmt, 3)
            reader.setOnImageAvailableListener({ r -> onRawImage(r) }, bgHandler)
            rawReader = reader

            val outputs = ArrayList<OutputConfiguration>()
            outputs.add(OutputConfiguration(reader.surface).also { oc ->
                cand.physicalId?.let { oc.setPhysicalCameraId(it) }
            })

            previewSurface = null
            if (previewEnabled) {
                val st = textureView.surfaceTexture
                if (st != null) {
                    val ps = choosePreviewSize(cand, rawSize)
                    st.setDefaultBufferSize(ps.width, ps.height)
                    val surf = Surface(st)
                    previewSurface = surf
                    outputs.add(OutputConfiguration(surf).also { oc ->
                        cand.physicalId?.let { oc.setPhysicalCameraId(it) }
                    })
                    log("Preview: ${ps.width}x${ps.height}")
                    previewSizeInUse = ps
                    runOnUiThread { updateViewfinderLayout() }
                } else {
                    log("PERINGATAN: surfaceTexture belum siap, sesi tanpa preview")
                }
            }

            val cfg = SessionConfiguration(
                sessionOpMode, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice !== device) { // kamera sudah ditutup/diganti saat sesi ini siap
                            log("Sesi usang diabaikan")
                            try { session.close() } catch (_: Throwable) {}
                            return
                        }
                        log("Sesi terkonfigurasi (${outputs.size} output)")
                        captureSession = session
                        startPreview(device, session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        log("ERROR: onConfigureFailed (operating mode $sessionOpMode). Kombinasi stream RAW+preview ditolak driver. " +
                                "Coba tombol Preview: OFF atau kamera lain.")
                        if (sessionOpMode != 0 && cameraDevice === device) {
                            // mode vendor ditolak (mis. kamera lain atau HP lain): kembali ke mode normal 0
                            log("Mode sesi $sessionOpMode ditolak; kembali ke 0 dan membuka ulang kamera")
                            opModeIdx = 0
                            saveOpMode()
                            runOnUiThread {
                                btnOpMode.text = opModeLabel()
                                openSelectedCamera()
                            }
                        }
                    }

                    override fun onClosed(session: CameraCaptureSession) {
                        log("Sesi ditutup")
                    }
                })
            log("Membuat sesi dengan operating mode $sessionOpMode (0x${Integer.toHexString(sessionOpMode)})")
            device.createCaptureSession(cfg)
        } catch (e: CameraAccessException) {
            logE("createSession CameraAccessException reason=${e.reason}", e)
        } catch (t: Throwable) {
            logE("createSession", t)
        }
    }

    private val modeNames = arrayOf(
        "A: STILL single",
        "B: PREVIEW-template single",
        "C: manual (AE off, NR/EDGE off)",
        "D: RAW streaming (ambil frame terbaru)"
    )
    private var captureMode = 0

    @Volatile
    private var wantShot = false

    private fun cycleMode() {
        captureMode = (captureMode + 1) % modeNames.size
        wantShot = false
        failCount = 0
        log("Mode capture -> ${modeNames[captureMode]}")
        updateUi()
        val device = cameraDevice
        val session = captureSession
        if (device != null && session != null) {
            try {
                session.stopRepeating()
            } catch (t: Throwable) {
                logE("stopRepeating", t)
            }
            startPreview(device, session)
        }
    }

    private fun startPreview(device: CameraDevice, session: CameraCaptureSession, quiet: Boolean = false) {
        val surf = previewSurface
        val raw = rawReader
        val streamRaw = captureMode == 3 && uiMode == UiMode.DEBUG
        if (surf == null && !streamRaw) return
        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            if (surf != null) req.addTarget(surf)
            if (streamRaw && raw != null) req.addTarget(raw.surface)
            if (uiMode == UiMode.PRO) {
                applyPro(req)
            } else {
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session.setRepeatingRequest(req.build(), if (streamRaw) captureCallback else previewCallback, bgHandler)
            if (!quiet) log("Repeating request berjalan (preview=${surf != null}, rawStream=$streamRaw, menu=$uiMode)")
        } catch (e: CameraAccessException) {
            logE("startPreview CameraAccessException reason=${e.reason}", e)
        } catch (t: Throwable) {
            logE("startPreview", t)
        }
    }

    private fun closeCamera() {
        afPending = false
        if (bracketRunning) bracketEnd("kamera ditutup")
        try {
            captureSession?.close()
        } catch (t: Throwable) {
            logE("close session", t)
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (t: Throwable) {
            logE("close device", t)
        }
        cameraDevice = null
        synchronized(pendingImages) {
            pendingImages.values.forEach { try { it.close() } catch (_: Throwable) {} }
            pendingImages.clear()
            pendingResults.clear()
        }
        try {
            rawReader?.close()
        } catch (_: Throwable) {
        }
        rawReader = null
        previewSurface?.release()
        previewSurface = null
    }

    // =====================================================================
    // Capture RAW
    // =====================================================================
    private fun captureRaw() {
        val device = cameraDevice
        val session = captureSession
        val reader = rawReader
        if (device == null || session == null || reader == null) {
            log("Belum siap capture (kamera/sesi belum terbuka)"); return
        }
        if (uiMode == UiMode.PRO) {
            captureProStill(device, session, reader)
            return
        }
        if (captureMode == 3) {
            wantShot = true
            log("Mode D: menunggu frame RAW berikutnya dari stream...")
            return
        }
        try {
            val cand = candidates[selectedIndex]
            val req = if (captureMode == 1)
                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            else
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            req.addTarget(reader.surface)
            if (captureMode == 2) {
                val c = cand.chars
                val expR = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val exp = 16_000_000L.coerceIn(expR?.lower ?: 1_000_000L, expR?.upper ?: 100_000_000L)
                val iso = 200.coerceIn(isoR?.lower ?: 100, isoR?.upper ?: 800)
                req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                req.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                req.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                req.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                req.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                log("Manual: exposure=${exp}ns ISO=$iso")
            } else {
                req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            log("Memicu capture RAW [mode ${modeNames[captureMode]}] pada ${cand.label} ...")
            session.capture(req.build(), captureCallback, bgHandler)
        } catch (e: CameraAccessException) {
            logE("captureRaw CameraAccessException reason=${e.reason}", e)
        } catch (t: Throwable) {
            logE("captureRaw", t)
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            val t = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            if (captureMode == 3) {
                synchronized(pendingImages) {
                    pendingResults[t] = result
                    if (pendingResults.size > 10) pendingResults.keys.minOrNull()?.let { pendingResults.remove(it) }
                    if (wantShot) tryProcess(t)
                }
                return
            }
            log("onCaptureCompleted frame=${result.frameNumber} sensorTs=$t")
            synchronized(pendingImages) {
                pendingResults[t] = result
                tryProcess(t)
            }
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            val reason = if (failure.reason == CaptureFailure.REASON_ERROR) "REASON_ERROR" else "REASON_FLUSHED"
            failCount++
            if (failCount <= 4 || failCount % 100 == 0) {
                log("ERROR: onCaptureFailed [${fmtName(selectedFormat)} / mode ${modeNames[captureMode]}] frame=${failure.frameNumber} reason=$reason imageCaptured=${failure.wasImageCaptured()} (gagal ke-$failCount)")
            }
        }
    }

    private fun onRawImage(reader: ImageReader) {
        val img = try {
            reader.acquireNextImage()
        } catch (t: Throwable) {
            logE("acquireNextImage", t); return
        } ?: return
        if (captureMode == 3 && !wantShot) {
            img.close(); return
        }
        val t = img.timestamp
        log("ImageReader: gambar tiba ts=$t")
        synchronized(pendingImages) {
            pendingImages[t] = img
            tryProcess(t)
        }
    }

    // dipanggil di dalam synchronized(pendingImages)
    private fun tryProcess(ts: Long) {
        val img = pendingImages[ts]
        val res = pendingResults[ts]
        if (img != null && res != null) {
            pendingImages.remove(ts)
            pendingResults.remove(ts)
            wantShot = false
            processCapture(img, res)
        }
    }

    // =====================================================================
    // Format, uji otomatis
    // =====================================================================
    private val fmtNames = mapOf(
        ImageFormat.RAW_SENSOR to "RAW_SENSOR", ImageFormat.RAW10 to "RAW10", ImageFormat.RAW12 to "RAW12",
        ImageFormat.RAW_PRIVATE to "RAW_PRIVATE", ImageFormat.YUV_420_888 to "YUV_420_888",
        ImageFormat.JPEG to "JPEG", ImageFormat.PRIVATE to "PRIVATE"
    )
    private fun fmtName(f: Int): String = fmtNames[f] ?: "0x${Integer.toHexString(f)}"

    private val testFormats = intArrayOf(
        ImageFormat.RAW_SENSOR, ImageFormat.RAW10, ImageFormat.RAW12, ImageFormat.YUV_420_888, ImageFormat.JPEG
    )
    private var selectedFormat = ImageFormat.YUV_420_888
    private var failCount = 0

    private fun availableFormats(cand: Candidate): List<Int> {
        val map = cand.chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        return testFormats.filter { (map.getOutputSizes(it)?.size ?: 0) > 0 }
    }

    private fun cycleFormat() {
        if (candidates.isEmpty() || autoActive) return
        val av = availableFormats(candidates[selectedIndex])
        if (av.isEmpty()) return
        val i = av.indexOf(selectedFormat)
        selectedFormat = av[(i + 1) % av.size]
        log("Format -> ${fmtName(selectedFormat)}")
        openSelectedCamera()
    }

    @Volatile private var autoActive = false
    @Volatile private var autoOk = false
    private var autoLastFmt = -1
    private val autoQueue = ArrayList<IntArray>()

    private fun runAutoTest() {
        if (candidates.isEmpty() || autoActive) return
        val cand = candidates[selectedIndex]
        autoQueue.clear()
        for (f in availableFormats(cand)) for (m in 0..2) autoQueue.add(intArrayOf(f, m))
        previewEnabled = false
        autoLastFmt = -1
        autoActive = true
        log("=== UJI OTOMATIS ${cand.label}: ${autoQueue.size} kombinasi (preview OFF, mode A-C) ===")
        autoStep()
    }

    private fun autoStep() {
        val h = bgHandler ?: return
        if (!autoActive) return
        val job = autoQueue.removeFirstOrNull()
        if (job == null) {
            autoActive = false
            log("=== UJI OTOMATIS selesai ===")
            saveLogToDownloads()
            return
        }
        val f = job[0]
        val m = job[1]
        captureMode = m
        wantShot = false
        var delay = 800L
        if (f != autoLastFmt) {
            selectedFormat = f
            autoLastFmt = f
            openSelectedCamera()
            delay = 1800L
        }
        h.postDelayed({
            if (!autoActive) return@postDelayed
            autoOk = false
            failCount = 0
            captureRaw()
            h.postDelayed({
                if (!autoActive) return@postDelayed
                log("[UJI] ${fmtName(f)} / mode ${modeNames[m]} -> ${if (autoOk) "BERHASIL" else "GAGAL"}")
                autoStep()
            }, 2500L)
        }, delay)
    }

    // =====================================================================
    // Proses hasil capture
    // =====================================================================
    private fun expectedRowBytes(fmt: Int, w: Int, ps: Int): Int = when (fmt) {
        ImageFormat.RAW_SENSOR -> w * 2
        ImageFormat.RAW10 -> w * 5 / 4
        ImageFormat.RAW12 -> w * 3 / 2
        ImageFormat.YUV_420_888 -> w
        else -> w * ps
    }

    private fun unpackToRaw16(image: Image): ByteBuffer {
        val fmt = image.format
        val plane = image.planes[0]
        val src = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val w = image.width
        val h = image.height
        val rs = plane.rowStride
        val out = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.LITTLE_ENDIAN)
        val shorts = out.asShortBuffer()
        val row = ShortArray(w)
        for (y in 0 until h) {
            val rb = y * rs
            if (fmt == ImageFormat.RAW10) {
                var x = 0
                while (x < w) {
                    val b = rb + (x / 4) * 5
                    val lsb = src.get(b + 4).toInt() and 0xFF
                    for (i in 0 until 4) {
                        if (x + i < w) row[x + i] = (((src.get(b + i).toInt() and 0xFF) shl 2) or ((lsb shr (2 * i)) and 3)).toShort()
                    }
                    x += 4
                }
            } else { // RAW12
                var x = 0
                while (x < w) {
                    val b = rb + (x / 2) * 3
                    val lsb = src.get(b + 2).toInt() and 0xFF
                    for (i in 0 until 2) {
                        if (x + i < w) row[x + i] = (((src.get(b + i).toInt() and 0xFF) shl 4) or ((lsb shr (4 * i)) and 0xF)).toShort()
                    }
                    x += 2
                }
            }
            shorts.put(row)
        }
        out.rewind()
        return out
    }

    /** Nilai orientasi EXIF (1/6/3/8) dari SENSOR_ORIENTATION. */
    private fun exifOrientationOf(chars: CameraCharacteristics): Int =
        when ((chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) % 360) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

    private fun blackLevelsOf(chars: CameraCharacteristics, meta: CaptureResult): IntArray {
        val dyn = meta.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        if (dyn != null && dyn.size >= 4) return IntArray(4) { (dyn[it] + 0.5f).toInt() }
        val pat = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (pat != null) {
            return intArrayOf(
                pat.getOffsetForIndex(0, 0), pat.getOffsetForIndex(1, 0),
                pat.getOffsetForIndex(0, 1), pat.getOffsetForIndex(1, 1)
            )
        }
        return IntArray(4)
    }

    private fun colorMatrixOf(chars: CameraCharacteristics): IntArray? {
        val t = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val arr = Array(9) { android.util.Rational(0, 1) }
        t.copyElements(arr, 0)
        val out = IntArray(18)
        for (i in 0 until 9) {
            out[2 * i] = arr[i].numerator
            out[2 * i + 1] = arr[i].denominator
        }
        return out
    }

    private fun neutralOf(meta: CaptureResult): IntArray? {
        val n = meta.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT) ?: return null
        if (n.size < 3) return null
        val out = IntArray(6)
        for (i in 0 until 3) {
            out[2 * i] = n[i].numerator
            out[2 * i + 1] = n[i].denominator
        }
        return out
    }

    /**
     * RAW10: deteksi layout buffer yang sebenarnya (v0.11). Bila HAL mengisi frame yang lebih kecil dari yang
     * diumumkan (mis. 3200x2400 di dalam buffer 4656x3496), DNG ditulis dengan ukuran sebenarnya lewat BayerDngWriter.
     */
    private fun processRaw10(image: Image, chars: CameraCharacteristics, meta: CaptureResult, base: String, analyze: Boolean = true,
                             collect: Boolean = false, saveFile: Boolean = true) {
        val plane = image.planes[0]
        val srcBuf = plane.buffer.duplicate()
        srcBuf.rewind()
        val data = ByteArray(srcBuf.remaining())
        srcBuf.get(data)
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.map { intArrayOf(it.width, it.height) } ?: emptyList()
        val lay = Raw10Layout.detect(data, plane.rowStride, image.width, image.height, sizes)
        log(lay.describe())
        if (analyze) log(analyzeColumns(image, base, lay))
        if (collect) {
            try {
                val cmI = colorMatrixOf(chars)
                val nvI = neutralOf(meta)
                val frame = BracketMerger.Frame(
                    Raw10Layout.unpack(data, lay), lay.width, lay.height,
                    blackLevelsOf(chars, meta),
                    chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023,
                    chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
                    meta.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    meta.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                    nvI?.let { a -> DoubleArray(3) { a[2 * it].toDouble() / a[2 * it + 1] } },
                    cmI?.let { a -> DoubleArray(9) { a[2 * it].toDouble() / a[2 * it + 1] } },
                    chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21,
                    exifOrientationOf(chars)
                )
                synchronized(bracketFrames) { bracketFrames.add(frame) }
                log("Frame bracket disimpan di memori untuk merge (${bracketFrames.size} frame)")
            } catch (t: Throwable) {
                logE("simpan frame bracket ke memori", t)
            }
        }
        if (!saveFile) {
            log("Frame tidak ditulis ke file (pengaturan 'Simpan frame asli' mati)")
            playSavedSound(true)
            return
        }
        val uri = saveToDownloads("$base.dng", "image/x-adobe-dng") { os ->
            if (lay.nominal) {
                val dng = DngCreator(chars, meta)
                try {
                    dng.setOrientation(exifOrientationOf(chars))
                    dng.writeByteBuffer(os, Size(image.width, image.height), unpackToRaw16(image), 0L)
                } finally {
                    dng.close()
                }
            } else {
                val m = BayerDngWriter.Meta(
                    chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
                    blackLevelsOf(chars, meta),
                    chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023,
                    colorMatrixOf(chars),
                    neutralOf(meta),
                    chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21,
                    exifOrientationOf(chars),
                    Build.MANUFACTURER, Build.MODEL, "CameraRawDebug $APP_VERSION",
                    meta.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    meta.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                )
                BayerDngWriter.writeRaw10(os, data, lay, m)
            }
        }
        if (!lay.nominal) DevelopSession.lastDngUri = uri   // editor hanya membaca DNG buatan BayerDngWriter
        log("DNG tersimpan: $OUT_DIR$base.dng ${lay.width}x${lay.height} ($uri)" +
            (if (lay.nominal) "" else " [layout dikoreksi; tanpa lens-shading/opcode DngCreator]"))
        runOnUiThread { Toast.makeText(this, "DNG tersimpan: $base.dng", Toast.LENGTH_LONG).show() }
        playSavedSound(true)
    }

    private fun processCapture(image: Image, result: TotalCaptureResult) {
        if (uiMode == UiMode.PRO) {
            processProCapture(image, result)
            return
        }
        val cand = candidates[selectedIndex]
        val fmt = image.format
        val fname = fmtName(fmt)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val base = "${fname}_${APP_VERSION}_${stamp}_cam${cand.physicalId ?: cand.logicalId}"
        try {
            val sb = StringBuilder("--- CAPTURE $base [mode ${modeNames[captureMode]}] ---\n")
            sb.append("  image=${image.width}x${image.height} format=$fname(${image.format}) planes=${image.planes.size}\n")
            if (fmt == ImageFormat.JPEG) {
                sb.append("  JPEG bytes=${image.planes[0].buffer.remaining()}\n")
            } else {
                val plane = image.planes[0]
                val expected = expectedRowBytes(fmt, image.width, plane.pixelStride)
                sb.append("  plane0: pixelStride=${plane.pixelStride} rowStride=${plane.rowStride} bufferCapacity=${plane.buffer.capacity()}\n")
                sb.append("  expected rowStride=$expected -> padding/baris=${plane.rowStride - expected} byte")
                sb.append(if (plane.rowStride == expected) " (TANPA padding)\n" else " (ADA padding; wajib dihormati saat membaca)\n")
                sb.append("  expected total=${plane.rowStride.toLong() * image.height} byte, actual=${plane.buffer.capacity()} byte\n")
            }
            sb.append("  cropRect=${image.cropRect} timestamp=${image.timestamp}\n")
            sb.append("  ISO=${result.get(CaptureResult.SENSOR_SENSITIVITY)} exposure(ns)=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}")
            sb.append(" frameDuration(ns)=${result.get(CaptureResult.SENSOR_FRAME_DURATION)}")
            sb.append(" focusDist=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} focal=${result.get(CaptureResult.LENS_FOCAL_LENGTH)}")
            sb.append(" afState=${result.get(CaptureResult.CONTROL_AF_STATE)}\n")
            sb.append("  physicalResults=${result.physicalCameraResults.keys}")
            log(sb.toString())

            when (fmt) {
                ImageFormat.RAW10 -> {
                    val physResult: CaptureResult =
                        cand.physicalId?.let { result.physicalCameraResults[it] } ?: result
                    processRaw10(image, cand.chars, physResult, base)
                }
                ImageFormat.RAW_SENSOR, ImageFormat.RAW12 -> {
                    log(analyzeColumns(image, base))
                    val physResult: CaptureResult =
                        cand.physicalId?.let { result.physicalCameraResults[it] } ?: result
                    val dng = DngCreator(cand.chars, physResult)
                    try {
                        dng.setOrientation(exifOrientationOf(cand.chars))
                        val uri = saveToDownloads("$base.dng", "image/x-adobe-dng") { os ->
                            if (fmt == ImageFormat.RAW_SENSOR) {
                                dng.writeImage(os, image)
                            } else {
                                // DngCreator firmware ini menolak RAW10/RAW12 -> ubah ke 16-bit tak-terpak
                                dng.writeByteBuffer(os, Size(image.width, image.height), unpackToRaw16(image), 0L)
                            }
                        }
                        log("DNG tersimpan: $OUT_DIR$base.dng ($uri)")
                        runOnUiThread { Toast.makeText(this, "DNG tersimpan: $base.dng", Toast.LENGTH_LONG).show() }
                        playSavedSound(true)
                    } finally {
                        dng.close()
                    }
                }
                ImageFormat.YUV_420_888 -> log(analyzeColumns(image, base))
                ImageFormat.JPEG -> {
                    val buf = image.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    saveToDownloads("$base.jpg", "image/jpeg") { os -> os.write(bytes) }
                    log("JPEG tersimpan: $OUT_DIR$base.jpg")
                    playSavedSound(true)
                }
                else -> log("Format $fname belum ditangani aplikasi ini")
            }
            autoOk = true
        } catch (e: IOException) {
            logE("I/O saat menyimpan", e)
        } catch (e: IllegalArgumentException) {
            logE("DngCreator/writeImage IllegalArgumentException (metadata atau ukuran tidak cocok?)", e)
        } catch (t: Throwable) {
            logE("processCapture", t)
            playSavedSound(false)
        } finally {
            try {
                image.close()
            } catch (_: Throwable) {
            }
            saveLogToDownloads()
        }
    }

    // =====================================================================
    // Analisis kolom: cari kolom yang menyimpang dari tetangga satu-warna
    // =====================================================================
    private fun analyzeColumns(image: Image, base: String, lay: Raw10Layout.Layout? = null): String {
        return try {
            val fmt = image.format
            val plane = image.planes[0]
            val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val w = lay?.width ?: image.width
            val h = lay?.height ?: image.height
            val rs = lay?.stride ?: plane.rowStride
            val ps = plane.pixelStride
            val bayer = fmt != ImageFormat.YUV_420_888
            val rowBytes = expectedRowBytes(fmt, w, ps)
            val read: (Int, Int) -> Int = when (fmt) {
                ImageFormat.RAW_SENSOR -> { x, y -> buf.getShort(y * rs + x * ps).toInt() and 0xFFFF }
                ImageFormat.RAW10 -> { x, y ->
                    val b = y * rs + (x / 4) * 5
                    val i = x % 4
                    ((buf.get(b + i).toInt() and 0xFF) shl 2) or (((buf.get(b + 4).toInt() and 0xFF) shr (2 * i)) and 3)
                }
                ImageFormat.RAW12 -> { x, y ->
                    val b = y * rs + (x / 2) * 3
                    val i = x % 2
                    ((buf.get(b + i).toInt() and 0xFF) shl 4) or (((buf.get(b + 2).toInt() and 0xFF) shr (4 * i)) and 0xF)
                }
                ImageFormat.YUV_420_888 -> { x, y -> buf.get(y * rs + x * ps).toInt() and 0xFF }
                else -> return "ANALISIS: format tidak didukung"
            }
            val step = 3 // langkah ganjil -> kedua paritas baris Bayer ikut disampel
            val sums = DoubleArray(w)
            var n = 0
            var y = 0
            while (y < h) {
                if (y.toLong() * rs + rowBytes > buf.limit()) break
                for (x in 0 until w) sums[x] += read(x, y).toDouble()
                n++
                y += step
            }
            if (n == 0 || w < 16) return "ANALISIS: data tidak cukup"
            val mean = DoubleArray(w) { sums[it] / n }
            val globalMean = mean.average()

            // Estimasi noise piksel dari selisih piksel satu-warna bertetangga (x dan x+2) di patch tengah:
            // kebal terhadap gradien adegan (v0.11; sebelumnya memakai simpangan baku patch dan bisa jatuh ke area kosong)
            val cx = max(0, w / 2 - 32) and 1.inv()
            val cy = max(0, h / 2 - 32) and 1.inv()
            var dsum = 0.0
            var dn = 0
            var dy = 0
            while (dy < 64 && cy + dy < h) {
                var dx = 0
                while (dx < 62 && cx + dx + 2 < w) {
                    val d = (read(cx + dx, cy + dy) - read(cx + dx + 2, cy + dy)).toDouble()
                    dsum += d * d
                    dn++
                    dx += 2
                }
                dy += 2
            }
            val pixNoise = if (dn > 0) sqrt(dsum / dn / 2.0) else 0.0
            val noiseCol = pixNoise / sqrt(n.toDouble())

            val s1 = if (bayer) 2 else 1
            val s2 = s1 * 2
            val dev = DoubleArray(w)
            for (x in s2 until w - s2) {
                val ref = (mean[x - s2] + mean[x - s1] + mean[x + s1] + mean[x + s2]) / 4.0
                dev[x] = mean[x] - ref
            }
            val range = s2 until w - s2
            val absDevs = range.map { abs(dev[it]) }.sorted()
            val sigmaMad = absDevs[absDevs.size / 2] * 1.4826
            val rmsDev = sqrt(range.sumOf { dev[it] * dev[it] } / range.count())
            val thr = max(6 * noiseCol, if (bayer) 1.0 else 0.5)
            val flagged = range.filter { abs(dev[it]) > thr }

            // CSV profil kolom untuk dianalisis lebih lanjut (FFT, periodisitas, dsb)
            try {
                val csv = StringBuilder("x,mean,dev\n")
                for (x in 0 until w) csv.append(x).append(',').append(f2(mean[x])).append(',').append(f2(dev[x])).append('\n')
                saveToDownloads("colprofile_$base.csv", "text/csv") { os -> os.write(csv.toString().toByteArray()) }
            } catch (t: Throwable) {
                logE("simpan CSV profil kolom", t)
            }

            val sb = StringBuilder("--- ANALISIS KOLOM ${fmtName(fmt)} (${n} baris disampel, langkah $step) ---\n")
            sb.append("  rata-rata global=${f1(globalMean)}\n")
            sb.append("  noise piksel (patch tengah)=${f2(pixNoise)} -> noise yang diharapkan pada rata-rata kolom=${f2(noiseCol)}\n")
            val ratioTxt = if (pixNoise < 0.05) "n/a (noise piksel ~0: patch seragam atau kosong, rasio tidak bermakna)" else f1(rmsDev / max(noiseCol, 1e-6))
            sb.append("  deviasi antar-kolom: RMS=${f2(rmsDev)} | sigma(MAD)=${f2(sigmaMad)} | rasio RMS/noise=$ratioTxt\n")
            sb.append("  (rasio >> 3 pada frame gelap/rata = ada pola kolom tetap/fixed-pattern; frame bergambar ikut menaikkan rasio)\n")
            sb.append("  ambang=${f2(thr)} | kolom menyimpang=${flagged.size} dari ${range.count()}\n")
            val phase = (0 until 4).map { ph -> range.filter { it % 4 == ph }.let { l -> if (l.isEmpty()) 0.0 else l.sumOf { abs(dev[it]) } / l.size } }
            sb.append("  rata-rata |dev| per x mod 4: ${phase.joinToString { f2(it) }}\n")
            if (flagged.isNotEmpty()) {
                sb.append("  daftar (maks 40): ${flagged.take(40).joinToString { "x=$it(${f1s(dev[it])})" }}\n")
                val gaps = flagged.zipWithNext { a, b -> b - a }
                val top = gaps.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(3)
                sb.append("  selisih antar-kolom paling sering: ${top.joinToString { "${it.key}px x${it.value}" }}\n")
                sb.append("  distribusi x mod 8: ${flagged.groupingBy { it % 8 }.eachCount().toSortedMap()}\n")
            }
            sb.append("  profil lengkap disimpan: ${OUT_DIR}colprofile_$base.csv")
            sb.toString()
        } catch (t: Throwable) {
            "ANALISIS gagal: ${t.javaClass.simpleName}: ${t.message}\n${stack(t)}"
        }
    }

    // =====================================================================
    // PRO CAMERA UI: kontrol manual + simpan PNG / Linear DNG / JPEG
    // =====================================================================
    private class ProSettings {
        var aeAuto = true
        var iso = 100
        var exposureNs = 10_000_000L
        var evIndex = 0
        var afAuto = true
        var focusDiopter = 0f
        var awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
        var nrOff = false
        var edgeOff = false
    }

    private class ProRanges {
        var isoMin = 100
        var isoMax = 800
        var expMinNs = 1_000_000L
        var expMaxNs = 100_000_000L
        var maxFrameNs = 100_000_000L
        var minFocusDiopter = 0f
        var evStep = 0.1667f
        var evMinIdx = -12
        var evMaxIdx = 12
        var nrOffOk = false
        var nrOnMode = -1
        var edgeOffOk = false
        var edgeOnMode = -1
    }

    private val pro = ProSettings()
    private val ranges = ProRanges()
    private var wbModes: List<Int> = listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO)
    private var wbLabels: List<String> = listOf("Auto")
    private var bindingPro = false

    @Volatile private var lastIso = 0
    @Volatile private var lastExpNs = 0L
    @Volatile private var lastFocus = 0f
    private var lastLabelTs = 0L

    private val workExecutor = Executors.newSingleThreadExecutor()

    private lateinit var swAe: Switch
    private lateinit var tvIso: TextView
    private lateinit var sbIso: SeekBar
    private lateinit var btnIsoMin: Button
    private lateinit var btnIsoMax: Button
    private lateinit var tvShutter: TextView
    private lateinit var sbShutter: SeekBar
    private lateinit var btnShutMin: Button
    private lateinit var btnShutMax: Button
    private lateinit var tvEv: TextView
    private lateinit var sbEv: SeekBar
    private lateinit var swAf: Switch
    private lateinit var tvFocus: TextView
    private lateinit var sbFocus: SeekBar
    private lateinit var spWb: Spinner
    private lateinit var swNr: Switch
    private lateinit var swEdge: Switch
    private lateinit var rgSave: RadioGroup
    private lateinit var tvProInfo: TextView
    private lateinit var btnProCamera: Button
    private lateinit var btnProCapture: Button
    private lateinit var btnProBracket: Button

    private fun proRequiredFormat(): Int =
        when (proSave) {
            ProSave.JPEG -> ImageFormat.JPEG
            ProSave.RAW_DNG -> ImageFormat.RAW10
            else -> ImageFormat.YUV_420_888
        }

    // ---- ukuran foto: daftar normal + ukuran high-res (getHighResolutionOutputSizes) ----
    private var chosenSize: Size? = null
    private var sizeOptions: List<Size> = emptyList()
    private lateinit var spSize: Spinner

    // ---- v0.17.4: mode operasi sesi vendor (operating mode), mengikuti kunci opmode di konfigurasi GCam ----
    // 0 = normal. Nilai lain dari XML GCam pengguna: 40971 (0xA00B), 262144 (0x40000), 40976 (0xA010), 61444 (0xF004).
    private val opModes = intArrayOf(0, 40971, 262144, 40976, 61444)
    // Terbukti di OnePlus 8 (id=0): hanya 40971 (0xA00B) memberi RAW10 penuh 4656x3496 (bidang pandang lebar, buffer 100% terisi);
    // mode 0, 262144, 40976, 61444 memberi potongan 3200x2400 di dalam buffer 4656x3496.
    private var opModeIdx = -1
    private val sessionOpMode: Int get() = opModes[opModeIdx.coerceIn(0, opModes.size - 1)]

    private fun initOpMode() {
        val sp = getSharedPreferences("camera_raw_debug", MODE_PRIVATE)
        val saved = sp.getInt("opmode", Int.MIN_VALUE)
        val idx = if (saved != Int.MIN_VALUE) opModes.indexOf(saved)
                  else if (Build.MANUFACTURER.equals("OnePlus", ignoreCase = true)) opModes.indexOf(40971) else 0
        opModeIdx = if (idx >= 0) idx else 0
    }

    private fun saveOpMode() {
        getSharedPreferences("camera_raw_debug", MODE_PRIVATE).edit().putInt("opmode", sessionOpMode).apply()
    }
    private lateinit var btnOpMode: Button
    private lateinit var btnSize: Button

    private fun areaOf(sz: Size): Long = sz.width.toLong() * sz.height

    private fun sizesFor(c: CameraCharacteristics, fmt: Int): List<Size> {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val std = map.getOutputSizes(fmt)?.toList() ?: emptyList()
        val hi = map.getHighResolutionOutputSizes(fmt)?.toList() ?: emptyList()
        return (std + hi).distinct()
    }

    /** Pilihan pengguna bila valid; Pro: 4000x3000 bila ada; selain itu ukuran terbesar (termasuk high-res). */
    private fun chooseStillSize(sizes: List<Size>): Size? {
        val c = chosenSize
        if (c != null && sizes.contains(c)) return c
        if (uiMode == UiMode.PRO) {
            val pref = sizes.firstOrNull { it.width == 4000 && it.height == 3000 }
            if (pref != null) return pref
        }
        return sizes.maxByOrNull { areaOf(it) }
    }

    private fun rebuildSizeUi() {
        val cand = candidates.getOrNull(selectedIndex) ?: return
        val all = sizesFor(cand.chars, selectedFormat).sortedByDescending { areaOf(it) }
        sizeOptions = all
        val eff = chooseStillSize(all)
        val labels = all.map { "${it.width}x${it.height} (${f1(areaOf(it) / 1e6)} MP)" }
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spSize.adapter = ad
        val i = all.indexOf(eff)
        if (i >= 0) spSize.setSelection(i)
        btnSize.text = if (eff != null) "${eff.width}x${eff.height}" else "Ukuran"
    }

    private fun opModeLabel(): String =
        String.format(Locale.US, "Mode sesi: %d (0x%X)  | ketuk untuk ganti (kamera dibuka ulang)", sessionOpMode, sessionOpMode)

    private fun cycleOpMode() {
        opModeIdx = (opModeIdx + 1) % opModes.size
        saveOpMode()
        btnOpMode.text = opModeLabel()
        log("Mode sesi vendor -> ${sessionOpMode} (0x${Integer.toHexString(sessionOpMode)})")
        openSelectedCamera()
    }

    private fun cycleSize() {
        if (sizeOptions.isEmpty() || autoActive) return
        val i = sizeOptions.indexOf(chooseStillSize(sizeOptions))
        val next = sizeOptions[(i + 1) % sizeOptions.size]
        chosenSize = next
        log("Ukuran -> ${next.width}x${next.height}")
        openSelectedCamera()
    }

    private fun SeekBar.onUserChange(cb: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && !bindingPro) cb(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
    }

    // ---- pemetaan slider (skala logaritmik untuk ISO & shutter) ----
    private fun isoFromProgress(p: Int): Int {
        val lo = ranges.isoMin.toDouble()
        val hi = ranges.isoMax.toDouble()
        if (hi <= lo) return ranges.isoMin
        return (lo * (hi / lo).pow(p / 1000.0)).roundToInt().coerceIn(ranges.isoMin, ranges.isoMax)
    }

    private fun progressFromIso(iso: Int): Int {
        val lo = ranges.isoMin.toDouble()
        val hi = ranges.isoMax.toDouble()
        if (hi <= lo) return 0
        return (ln(iso.coerceAtLeast(1) / lo) / ln(hi / lo) * 1000.0).roundToInt().coerceIn(0, 1000)
    }

    private fun expFromProgress(p: Int): Long {
        val lo = ranges.expMinNs.toDouble()
        val hi = ranges.expMaxNs.toDouble()
        if (hi <= lo) return ranges.expMinNs
        return (lo * (hi / lo).pow(p / 1000.0)).toLong().coerceIn(ranges.expMinNs, ranges.expMaxNs)
    }

    private fun progressFromExp(ns: Long): Int {
        val lo = ranges.expMinNs.toDouble()
        val hi = ranges.expMaxNs.toDouble()
        if (hi <= lo) return 0
        return (ln(max(ns, 1L).toDouble() / lo) / ln(hi / lo) * 1000.0).roundToInt().coerceIn(0, 1000)
    }

    private fun fmtShutter(ns: Long): String =
        if (ns <= 0L) "-"
        else if (ns >= 950_000_000L) "${f1(ns / 1e9)} s"
        else "1/${(1e9 / ns).roundToInt()} s"

    // ---- rentang sensor per kamera ----
    private fun loadRanges(c: CameraCharacteristics) {
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        ranges.isoMin = iso?.lower ?: 100
        ranges.isoMax = iso?.upper ?: 800
        val ex = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        ranges.expMinNs = ex?.lower ?: 1_000_000L
        ranges.expMaxNs = ex?.upper ?: 100_000_000L
        ranges.maxFrameNs = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: ranges.expMaxNs
        ranges.minFocusDiopter = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1667f
        ranges.evStep = if (step > 0f) step else 0.1667f
        val er = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val twoEv = (2f / ranges.evStep).roundToInt()
        ranges.evMinIdx = max(er?.lower ?: -twoEv, -twoEv)
        ranges.evMaxIdx = min(er?.upper ?: twoEv, twoEv)

        val avail = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
        val wanted = listOf(
            CaptureRequest.CONTROL_AWB_MODE_AUTO to "Auto",
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent"
        )
        val ok = wanted.filter { it.first == CaptureRequest.CONTROL_AWB_MODE_AUTO || (avail != null && avail.contains(it.first)) }
        wbModes = ok.map { it.first }
        wbLabels = ok.map { it.second }

        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        ranges.nrOffOk = nr != null && nr.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        ranges.nrOnMode = if (nr != null && nr.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
        else if (nr != null && nr.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST)) CaptureRequest.NOISE_REDUCTION_MODE_FAST
        else -1
        val ed = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        ranges.edgeOffOk = ed != null && ed.contains(CaptureRequest.EDGE_MODE_OFF)
        ranges.edgeOnMode = if (ed != null && ed.contains(CaptureRequest.EDGE_MODE_HIGH_QUALITY)) CaptureRequest.EDGE_MODE_HIGH_QUALITY
        else if (ed != null && ed.contains(CaptureRequest.EDGE_MODE_FAST)) CaptureRequest.EDGE_MODE_FAST
        else -1

        log("Pro ranges: ISO ${ranges.isoMin}-${ranges.isoMax} | shutter ${fmtShutter(ranges.expMinNs)}..${fmtShutter(ranges.expMaxNs)} | " +
                "minFocus=${f2(ranges.minFocusDiopter)} dioptri | EV idx ${ranges.evMinIdx}..${ranges.evMaxIdx} step ${f2(ranges.evStep)} | " +
                "WB=${wbLabels.joinToString()} | NR_OFF=${ranges.nrOffOk} EDGE_OFF=${ranges.edgeOffOk}")
    }

    // ---- sinkronkan widget dengan rentang (thread UI) ----
    private fun syncProControls() {
        bindingPro = true
        try {
            pro.iso = pro.iso.coerceIn(ranges.isoMin, ranges.isoMax)
            pro.exposureNs = pro.exposureNs.coerceIn(ranges.expMinNs, ranges.expMaxNs)
            pro.evIndex = pro.evIndex.coerceIn(ranges.evMinIdx, ranges.evMaxIdx)
            pro.focusDiopter = pro.focusDiopter.coerceIn(0f, max(ranges.minFocusDiopter, 0f))
            sbIso.progress = progressFromIso(pro.iso)
            sbShutter.progress = progressFromExp(pro.exposureNs)
            sbEv.max = max(ranges.evMaxIdx - ranges.evMinIdx, 1)
            sbEv.progress = pro.evIndex - ranges.evMinIdx
            if (ranges.minFocusDiopter > 0f) {
                sbFocus.progress = (pro.focusDiopter / ranges.minFocusDiopter * 1000f).roundToInt().coerceIn(0, 1000)
            } else {
                pro.afAuto = true
                swAf.isChecked = true
                sbFocus.progress = 0
            }
            val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, wbLabels)
            ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spWb.adapter = ad
            val wi = wbModes.indexOf(pro.awbMode)
            if (wi >= 0) spWb.setSelection(wi) else {
                pro.awbMode = wbModes[0]
                spWb.setSelection(0)
            }
            pro.nrOff = pro.nrOff && ranges.nrOffOk
            pro.edgeOff = pro.edgeOff && ranges.edgeOffOk
            swNr.isChecked = pro.nrOff
            swEdge.isChecked = pro.edgeOff
            swNr.isEnabled = ranges.nrOffOk
            swEdge.isEnabled = ranges.edgeOffOk
            rebuildSizeUi()
        } finally {
            bindingPro = false
        }
        updateProLabels()
    }

    private fun bindProControls() {
        spSize = findViewById(R.id.spSize)
        btnSize = findViewById(R.id.btnSize)
        btnSize.setOnClickListener { cycleSize() }
        btnOpMode = Button(this)
        btnOpMode.isAllCaps = false
        btnOpMode.textSize = 12f
        btnOpMode.text = opModeLabel()
        btnOpMode.setOnClickListener { cycleOpMode() }
        proPanel.addView(btnOpMode, 1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        spSize.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (bindingPro) return
                val picked = sizeOptions.getOrNull(position) ?: return
                if (picked != chooseStillSize(sizeOptions)) {
                    chosenSize = picked
                    log("Ukuran -> ${picked.width}x${picked.height}")
                    openSelectedCamera()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        swAe = findViewById(R.id.swAe)
        tvIso = findViewById(R.id.tvIso)
        sbIso = findViewById(R.id.sbIso)
        btnIsoMin = findViewById(R.id.btnIsoMin)
        btnIsoMax = findViewById(R.id.btnIsoMax)
        tvShutter = findViewById(R.id.tvShutter)
        sbShutter = findViewById(R.id.sbShutter)
        btnShutMin = findViewById(R.id.btnShutMin)
        btnShutMax = findViewById(R.id.btnShutMax)
        tvEv = findViewById(R.id.tvEv)
        sbEv = findViewById(R.id.sbEv)
        swAf = findViewById(R.id.swAf)
        tvFocus = findViewById(R.id.tvFocus)
        sbFocus = findViewById(R.id.sbFocus)
        spWb = findViewById(R.id.spWb)
        swNr = findViewById(R.id.swNr)
        swEdge = findViewById(R.id.swEdge)
        rgSave = findViewById(R.id.rgSave)
        tvProInfo = findViewById(R.id.tvProInfo)
        btnProCamera = findViewById(R.id.btnProCamera)
        btnProCapture = findViewById(R.id.btnProCapture)
        btnProBracket = findViewById(R.id.btnProBracket)

        swAe.setOnCheckedChangeListener { _, checked ->
            if (!bindingPro) {
                pro.aeAuto = checked
                if (!checked) { // mulai manual dari nilai AE terakhir
                    if (lastIso > 0) pro.iso = lastIso.coerceIn(ranges.isoMin, ranges.isoMax)
                    if (lastExpNs > 0L) pro.exposureNs = lastExpNs.coerceIn(ranges.expMinNs, ranges.expMaxNs)
                    bindingPro = true
                    try {
                        sbIso.progress = progressFromIso(pro.iso)
                        sbShutter.progress = progressFromExp(pro.exposureNs)
                    } finally {
                        bindingPro = false
                    }
                }
                updateProLabels()
                scheduleProUpdate()
            }
        }
        sbIso.onUserChange { p -> pro.iso = isoFromProgress(p); updateProLabels(); scheduleProUpdate() }
        btnIsoMin.setOnClickListener { setIsoProgress(0) }
        btnIsoMax.setOnClickListener { setIsoProgress(1000) }
        sbShutter.onUserChange { p -> pro.exposureNs = expFromProgress(p); updateProLabels(); scheduleProUpdate() }
        btnShutMin.setOnClickListener { setShutterProgress(0) }
        btnShutMax.setOnClickListener { setShutterProgress(1000) }
        sbEv.onUserChange { p -> pro.evIndex = ranges.evMinIdx + p; updateProLabels(); scheduleProUpdate() }

        swAf.setOnCheckedChangeListener { _, checked ->
            if (!bindingPro) {
                pro.afAuto = checked
                if (!checked && ranges.minFocusDiopter > 0f) {
                    pro.focusDiopter = lastFocus.coerceIn(0f, ranges.minFocusDiopter)
                    bindingPro = true
                    try {
                        sbFocus.progress = (pro.focusDiopter / ranges.minFocusDiopter * 1000f).roundToInt().coerceIn(0, 1000)
                    } finally {
                        bindingPro = false
                    }
                }
                updateProLabels()
                scheduleProUpdate()
            }
        }
        sbFocus.onUserChange { p -> pro.focusDiopter = ranges.minFocusDiopter * p / 1000f; updateProLabels(); scheduleProUpdate() }

        spWb.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (bindingPro) return
                val m = wbModes.getOrNull(position) ?: return
                pro.awbMode = m
                scheduleProUpdate()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        swNr.setOnCheckedChangeListener { _, checked -> if (!bindingPro) { pro.nrOff = checked; scheduleProUpdate() } }
        swEdge.setOnCheckedChangeListener { _, checked -> if (!bindingPro) { pro.edgeOff = checked; scheduleProUpdate() } }

        rgSave.setOnCheckedChangeListener { _, id ->
            val s = when (id) {
                R.id.rbDng -> ProSave.LINEAR_DNG
                R.id.rbRaw -> ProSave.RAW_DNG
                R.id.rbJpeg -> ProSave.JPEG
                else -> ProSave.PNG
            }
            onProSaveChanged(s)
        }
        btnProCamera.setOnClickListener { cycleCamera() }
        btnProCapture.setOnClickListener { captureRaw() }
        btnProBracket.setOnClickListener { startBracket() }
        bindBracketControls()
    }

    private fun setIsoProgress(p: Int) {
        pro.iso = isoFromProgress(p)
        bindingPro = true
        try { sbIso.progress = p } finally { bindingPro = false }
        updateProLabels()
        scheduleProUpdate()
    }

    private fun setShutterProgress(p: Int) {
        pro.exposureNs = expFromProgress(p)
        bindingPro = true
        try { sbShutter.progress = p } finally { bindingPro = false }
        updateProLabels()
        scheduleProUpdate()
    }

    private fun onProSaveChanged(s: ProSave) {
        if (s == ProSave.RAW_DNG && uiMode == UiMode.PRO) {
            val cand = candidates.getOrNull(selectedIndex)
            if (cand != null && sizesFor(cand.chars, ImageFormat.RAW10).isEmpty()) {
                log("Pro: ${cand.label} tidak punya RAW10, format simpan tetap ${proSave}")
                Toast.makeText(this, "Kamera ini tidak mendukung RAW10", Toast.LENGTH_LONG).show()
                rgSave.check(when (proSave) {
                    ProSave.LINEAR_DNG -> R.id.rbDng
                    ProSave.JPEG -> R.id.rbJpeg
                    else -> R.id.rbPng
                })
                return
            }
        }
        proSave = s
        log("Pro: format simpan -> $s")
        if (uiMode == UiMode.PRO) {
            val need = proRequiredFormat()
            if (need != selectedFormat) { // PNG/DNG memakai YUV, JPEG memakai stream JPEG -> sesi dibuat ulang
                selectedFormat = need
                openSelectedCamera()
            }
        }
        updateUi()
    }

    private fun refreshProInfo() {
        val c = candidates.getOrNull(selectedIndex)
        tvProInfo.text = if (c == null) "-" else "${c.label} | stream ${fmtName(selectedFormat)} | simpan: $proSave"
        btnProCamera.text = if (candidates.isEmpty()) "Kamera" else "Kamera ${selectedIndex + 1}/${candidates.size}"
    }

    private fun updateProLabels() {
        runOnUiThread {
            val p = pro
            tvIso.text = if (p.aeAuto) "ISO: auto ($lastIso)" else "ISO: ${p.iso}"
            val slowNs = if (p.aeAuto) lastExpNs else p.exposureNs
            val slowHint = if (slowNs > 25_000_000L) "  - lambat, risiko goyang (tripod / ISO lebih tinggi)" else ""
            tvShutter.text = (if (p.aeAuto) "Shutter: auto (${fmtShutter(lastExpNs)})" else "Shutter: ${fmtShutter(p.exposureNs)}") + slowHint
            tvEv.text = "EV: ${f1s(p.evIndex * ranges.evStep)}" + if (p.aeAuto) "" else "  (hanya aktif saat AE otomatis)"
            tvFocus.text = when {
                ranges.minFocusDiopter <= 0f -> "Fokus: tetap (lensa ini tidak punya fokus manual)"
                p.afAuto -> "Fokus: otomatis"
                p.focusDiopter < 0.05f -> "Fokus: tak hingga"
                else -> "Fokus: ${f2(1f / p.focusDiopter)} m"
            }
            val man = !p.aeAuto
            sbIso.isEnabled = man
            btnIsoMin.isEnabled = man
            btnIsoMax.isEnabled = man
            sbShutter.isEnabled = man
            btnShutMin.isEnabled = man
            btnShutMax.isEnabled = man
            sbEv.isEnabled = p.aeAuto
            swAf.isEnabled = ranges.minFocusDiopter > 0f
            sbFocus.isEnabled = !p.afAuto && ranges.minFocusDiopter > 0f
            updateBracketLabels()
        }
    }

    // ---- terapkan pengaturan Pro ke request (preview & still) ----
    private fun applyPro(req: CaptureRequest.Builder) {
        val p = pro
        req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (p.aeAuto) {
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            req.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p.evIndex)
        } else {
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            req.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso)
            req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs)
            val frame = min(max(p.exposureNs, 33_333_333L), ranges.maxFrameNs)
            req.set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
        }
        if (p.afAuto || ranges.minFocusDiopter <= 0f) {
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            req.set(CaptureRequest.LENS_FOCUS_DISTANCE, p.focusDiopter)
        }
        req.set(CaptureRequest.CONTROL_AWB_MODE, p.awbMode)
        // bracket YUV: keseimbangan putih ikut tertanam di tiap frame, jadi dikunci agar warna antar frame sama
        if (yuvBracket && bracketRunning) req.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        if (p.nrOff && ranges.nrOffOk) req.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        else if (ranges.nrOnMode >= 0) req.set(CaptureRequest.NOISE_REDUCTION_MODE, ranges.nrOnMode)
        if (p.edgeOff && ranges.edgeOffOk) req.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        else if (ranges.edgeOnMode >= 0) req.set(CaptureRequest.EDGE_MODE, ranges.edgeOnMode)
    }

    private val proUpdateRunnable = Runnable {
        val d = cameraDevice
        val s = captureSession
        if (uiMode == UiMode.PRO && d != null && s != null) startPreview(d, s, true)
    }

    private fun scheduleProUpdate() {
        val h = bgHandler ?: return
        h.removeCallbacks(proUpdateRunnable)
        h.postDelayed(proUpdateRunnable, 60L)
    }

    /** Callback repeating request: mencatat nilai AE/AF terakhir untuk label & titik awal mode manual. */
    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (afPending) {
                val st = result.get(CaptureResult.CONTROL_AF_STATE)
                if (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    finishAf("AF_STATE=$st")
                }
            }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExpNs = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocus = it }
            if (bracketRunning && bracketWaitAe && bracketMode == BracketMode.AE) bracketOnPreviewResult(result)
            if (uiMode == UiMode.PRO && pro.aeAuto) {
                val now = System.currentTimeMillis()
                if (now - lastLabelTs > 500L) {
                    lastLabelTs = now
                    updateProLabels()
                }
            }
        }
    }

    // ---- capture & simpan ----
    @Volatile private var afPending = false
    private val afTimeoutRunnable = Runnable { finishAf("timeout") }

    /** Pro + autofokus: kunci fokus dulu (AF trigger), baru ambil foto. Tanpa ini foto bisa diambil saat fokus masih bergeser. */
    private fun captureProStill(device: CameraDevice, session: CameraCaptureSession, reader: ImageReader) {
        if (afPending) {
            log("Masih menunggu fokus...")
            return
        }
        val surf = previewSurface
        if (!pro.afAuto || ranges.minFocusDiopter <= 0f || surf == null) {
            doProCapture(device, session, reader)
            return
        }
        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            req.addTarget(surf)
            applyPro(req)
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            afPending = true
            log("Mengunci fokus (AF trigger) sebelum capture...")
            session.capture(req.build(), null, bgHandler)
            bgHandler?.postDelayed(afTimeoutRunnable, 2500L)
        } catch (t: Throwable) {
            afPending = false
            logE("AF trigger gagal, capture langsung", t)
            doProCapture(device, session, reader)
        }
    }

    private fun finishAf(reason: String) {
        if (!afPending) return
        afPending = false
        bgHandler?.removeCallbacks(afTimeoutRunnable)
        val d = cameraDevice
        val s = captureSession
        val r = rawReader
        log("AF selesai ($reason)")
        if (d != null && s != null && r != null) doProCapture(d, s, r)
    }

    private fun cancelAfLock(device: CameraDevice, session: CameraCaptureSession) {
        val surf = previewSurface ?: return
        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            req.addTarget(surf)
            applyPro(req)
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(req.build(), null, bgHandler)
        } catch (t: Throwable) {
            logE("cancelAfLock", t)
        }
    }

    private fun doProCapture(device: CameraDevice, session: CameraCaptureSession, reader: ImageReader) {
        try {
            val cand = candidates[selectedIndex]
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            req.addTarget(reader.surface)
            applyPro(req)
            if (selectedFormat == ImageFormat.JPEG) {
                req.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                req.set(CaptureRequest.JPEG_ORIENTATION, cand.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
            }
            val tag = if (pro.aeAuto) "AE auto" else "ISO ${pro.iso}, ${fmtShutter(pro.exposureNs)}"
            log("Pro capture [${fmtName(selectedFormat)} -> $proSave] $tag pada ${cand.label}")
            session.capture(req.build(), captureCallback, bgHandler)
            if (pro.afAuto && ranges.minFocusDiopter > 0f && bracketRemaining == 0) cancelAfLock(device, session) // lanjut AF kontinu setelah foto
        } catch (e: CameraAccessException) {
            logE("captureProStill CameraAccessException reason=${e.reason}", e)
        } catch (t: Throwable) {
            logE("captureProStill", t)
        }
    }

    private fun processProCapture(image: Image, result: TotalCaptureResult) {
        val cand = candidates[selectedIndex]
        val rot = cand.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val save = proSave
        val bracketFrame = bracketRunning
        val stamp = if (bracketFrame) bracketStamp else SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tag = cand.physicalId ?: cand.logicalId
        val brTag = if (bracketFrame) bracketNameTag(result) else ""
        if (bracketFrame) bracketRecord(result)
        val fmt = image.format
        val sb = StringBuilder("--- PRO CAPTURE ${fmtName(fmt)} ${image.width}x${image.height} rotasi=$rot simpan=$save ---\n")
        for ((i, pl) in image.planes.withIndex()) {
            sb.append("  plane$i rowStride=${pl.rowStride} pixelStride=${pl.pixelStride} size=${pl.buffer.capacity()}\n")
        }
        sb.append("  ISO=${result.get(CaptureResult.SENSOR_SENSITIVITY)} exposure(ns)=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}\n")
        sb.append("  SCALER_CROP_REGION=${result.get(CaptureResult.SCALER_CROP_REGION)} operating mode sesi=$sessionOpMode")
        log(sb.toString())
        runOnUiThread { Toast.makeText(this, "Memproses & menyimpan...", Toast.LENGTH_SHORT).show() }
        try {
            workExecutor.execute {
                try {
                    val name: String
                    if (fmt == ImageFormat.YUV_420_888 && bracketFrame && yuvBracket) {
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        val yf = YuvHdrMerger.toFrame(image, expNs, iso)
                        val cnt = synchronized(yuvFrames) {
                            yuvFrames.add(yf)
                            yuvFrames.size
                        }
                        log("Frame YUV $cnt dikonversi ke RGB 8-bit: ${yf.w}x${yf.h}, ISO $iso, ${fmtShutter(expNs)} (disimpan di memori untuk merge; file per frame tidak ditulis)")
                        return@execute
                    }
                    if (fmt == ImageFormat.RAW10) {
                        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        val expMs = expNs / 1_000_000L
                        val expUs = expNs / 1000L
                        val base = "PRO_RAW10_${APP_VERSION}_${stamp}_cam${tag}${brTag}_iso${iso}_${expMs}ms_${expUs}us"
                        val physResult: CaptureResult =
                            cand.physicalId?.let { result.physicalCameraResults[it] } ?: result
                        processRaw10(image, cand.chars, physResult, base, analyze = false,
                            collect = bracketFrame, saveFile = (!bracketFrame || brKeepFrames || !cvReady))
                        return@execute
                    } else if (fmt == ImageFormat.JPEG) {
                        name = "PRO_${APP_VERSION}_${stamp}_cam$tag.jpg"
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        saveToDownloads(name, "image/jpeg") { os -> os.write(bytes) }
                    } else if (save == ProSave.LINEAR_DNG) {
                        name = "PRO_${APP_VERSION}_${stamp}_cam$tag.dng"
                        saveToDownloads(name, "image/x-adobe-dng") { os ->
                            LinearDngWriter.write(os, image, rot, Build.MANUFACTURER, Build.MODEL, "CameraRawDebug $APP_VERSION")
                        }
                    } else { // PNG (juga cadangan bila format simpan JPEG tetapi stream YUV)
                        name = "PRO_${APP_VERSION}_${stamp}_cam$tag.png"
                        saveToDownloads(name, "image/png") { os -> YuvConverter.writePng(image, rot, os) }
                    }
                    log("Pro tersimpan: $OUT_DIR$name")
                    runOnUiThread { Toast.makeText(this, "Tersimpan: $name", Toast.LENGTH_LONG).show() }
                    playSavedSound(true)
                } catch (t: Throwable) {
                    logE("processProCapture (simpan $save)", t)
                    runOnUiThread { Toast.makeText(this, "Gagal menyimpan, lihat log Debug", Toast.LENGTH_LONG).show() }
                    playSavedSound(false)
                } finally {
                    try { image.close() } catch (_: Throwable) {}
                    saveLogToDownloads()
                    if (bracketFrame) bracketFrameDone()
                }
            }
        } catch (t: Throwable) {
            logE("workExecutor.execute", t)
            try { image.close() } catch (_: Throwable) {}
            if (bracketFrame) bracketEnd("gagal menjadwalkan penyimpanan")
        }
    }

    // =====================================================================
    // Bracket (v0.14): 3 sampai 5 frame RAW10, tiap frame jadi DNG sendiri. Merge di aplikasi menyusul (v0.15).
    //  - Mode AE: AE compensation berbeda per frame (tidak berubah bila ISO/shutter AE sudah mentok).
    //  - Mode Shutter: ISO dan shutter frame tengah = nilai slider Pro (manual); frame lain hanya mengubah shutter.
    // Urutan frame: tengah, -1, +1, -2, +2 (dikali langkah EV). Peringatan shutter panjang tidak memblokir.
    // =====================================================================
    private enum class BracketMode { AE, SHUTTER }

    private class BracketRec(
        val offsetEv: Float,      // offset EV terhadap frame tengah (efektif, setelah dibatasi)
        val reqExpNs: Long,       // shutter yang diminta (mode Shutter), 0 untuk mode AE
        val evApplied: Int?,      // AE compensation yang dilaporkan HAL (mode AE)
        val iso: Int,
        val expNs: Long
    )

    private class BracketPlan(
        val offsets: List<Float>,
        val idx: List<Int>,       // mode AE: indeks AE compensation per frame
        val exp: List<Long>,      // mode Shutter: shutter per frame (ns)
        val notes: List<String>
    )

    private var brMode = BracketMode.AE
    private var brCount = 3
    private var brStepEv = 1.0f
    private var brWarnNs = 125_000_000L   // 0 = tanpa peringatan

    private val bracketSettleFrames = 6
    private val bracketSettleTimeoutMs = 2500L
    private val bracketFrameTimeoutMs = 20_000L

    @Volatile private var bracketRunning = false
    @Volatile private var bracketWaitAe = false
    @Volatile private var bracketRemaining = 0
    @Volatile private var bracketSkip = 0
    private var bracketMode = BracketMode.AE
    private var bracketOffsets: List<Float> = emptyList()
    private var bracketPlan: List<Int> = emptyList()
    private var bracketPlanExp: List<Long> = emptyList()
    private var bracketIdx = 0
    private var bracketCenter = 0
    private var bracketCenterIso = 0
    private var bracketCenterExp = 0L
    private var bracketStamp = ""
    private val bracketRecs = ArrayList<BracketRec>()

    // ---- Merge di aplikasi (v0.15) ----
    private var brMergeAuto = true
    private var brKeepFrames = true
    private var cvReady = false
    private val bracketFrames = ArrayList<BracketMerger.Frame>()     // frame bracket terakhir (urutan ambil; indeks 0 = frame tengah)
    @Volatile private var mergeRunning = false
    private var lastBracketStamp = ""
    private var lastBracketTag = ""
    private var lastBracketCalib = false

    // ---- Merge jalur YUV (v0.17): HP tanpa RAW, mis. Sony XZ2 ----
    private val yuvFrames = ArrayList<YuvHdrMerger.Frame>()
    @Volatile private var yuvBracket = false
    private var lastBracketYuv = false
    private var lastBracketExif = 6

    private val bracketSettleTimeout = Runnable { bracketShoot("batas waktu AE") }
    private val bracketFrameTimeout = Runnable { bracketEnd("frame tidak selesai dalam batas waktu") }

    private fun bracketSize(): Int = if (bracketMode == BracketMode.AE) bracketPlan.size else bracketPlanExp.size

    private fun toastLong(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun setBracketButtons(enabled: Boolean) {
        runOnUiThread {
            btnProBracket.isEnabled = enabled
            btnProCapture.isEnabled = enabled
            if (::tvBrPlan.isInitialized) findViewById<Button>(R.id.btnBrMerge).isEnabled = enabled
        }
    }

    private fun showEvOnSlider() {
        runOnUiThread {
            bindingPro = true
            try {
                sbEv.progress = (pro.evIndex - ranges.evMinIdx).coerceIn(0, sbEv.max)
            } finally {
                bindingPro = false
            }
            updateProLabels()
        }
    }

    private fun showExpOnSlider() {
        runOnUiThread {
            bindingPro = true
            try {
                sbIso.progress = progressFromIso(pro.iso)
                sbShutter.progress = progressFromExp(pro.exposureNs)
            } finally {
                bindingPro = false
            }
            updateProLabels()
        }
    }

    private fun evTag(v: Int): String = if (v < 0) "m${-v}" else "p$v"

    /** Offset EV dalam persepuluh EV, mis. -1,0 EV -> m10, +0,5 EV -> p5. */
    private fun offTag(off: Float): String {
        val t = (off * 10f).roundToInt()
        return if (t < 0) "m${-t}" else "p$t"
    }

    /** Offset EV per frame: tengah, -1, +1, -2, +2 (kali langkah EV), sebanyak brCount frame. */
    private fun brOffsetsEv(): List<Float> {
        val units = intArrayOf(0, -1, 1, -2, 2)
        return (0 until brCount.coerceIn(3, 5)).map { units[it] * brStepEv }
    }

    private fun buildBracketPlan(mode: BracketMode, centerIdx: Int, centerExpNs: Long): BracketPlan {
        val notes = ArrayList<String>()
        val offs = ArrayList<Float>()
        val idxs = ArrayList<Int>()
        val exps = ArrayList<Long>()
        val seen = HashSet<Long>()
        for (off in brOffsetsEv()) {
            if (mode == BracketMode.AE) {
                val st = if (ranges.evStep > 0f) ranges.evStep else 0.1667f
                val raw = centerIdx + (off / st).roundToInt()
                val idx = raw.coerceIn(ranges.evMinIdx, ranges.evMaxIdx)
                if (idx != raw) {
                    notes.add("EV ${f1s(off)} melewati batas AE compensation (${f1s(ranges.evMinIdx * st)}..${f1s(ranges.evMaxIdx * st)} EV), dibatasi")
                }
                if (!seen.add(idx.toLong())) {
                    notes.add("frame EV ${f1s(off)} sama dengan frame lain, dibuang")
                    continue
                }
                offs.add((idx - centerIdx) * st)
                idxs.add(idx)
            } else {
                val want = (centerExpNs * 2.0.pow(off.toDouble())).roundToLong()
                val e = want.coerceIn(ranges.expMinNs, ranges.expMaxNs)
                if (e != want) {
                    notes.add("shutter ${fmtShutter(want)} di luar batas HAL (${fmtShutter(ranges.expMinNs)}..${fmtShutter(ranges.expMaxNs)}), dibatasi ke ${fmtShutter(e)}")
                }
                if (!seen.add(e)) {
                    notes.add("frame ${f1s(off)} EV sama dengan frame lain setelah dibatasi, dibuang")
                    continue
                }
                offs.add((ln(e.toDouble() / max(centerExpNs, 1L).toDouble()) / ln(2.0)).toFloat())
                exps.add(e)
            }
        }
        if (mode == BracketMode.SHUTTER && exps.isNotEmpty()) {
            val longest = exps.maxOrNull() ?: 0L
            if (brWarnNs > 0L && longest > brWarnNs) {
                val total = exps.sum() / 1e9 + 1.5 * exps.size
                notes.add("PERINGATAN: shutter terpanjang ${fmtShutter(longest)} lebih lambat dari ${fmtShutter(brWarnNs)}; pakai tripod. Perkiraan total ${f1(total)} detik")
            }
        }
        return BracketPlan(offs, idxs, exps, notes)
    }

    // ---- UI bracket ----
    private lateinit var rgBrMode: RadioGroup
    private lateinit var spBrCount: Spinner
    private lateinit var spBrStep: Spinner
    private lateinit var spBrWarn: Spinner
    private lateinit var tvBrPlan: TextView

    private val brStepValues = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f)
    private val brWarnValues = longArrayOf(66_666_666L, 125_000_000L, 250_000_000L, 1_000_000_000L, 0L)

    private fun bindBracketControls() {
        rgBrMode = findViewById(R.id.rgBrMode)
        spBrCount = findViewById(R.id.spBrCount)
        spBrStep = findViewById(R.id.spBrStep)
        spBrWarn = findViewById(R.id.spBrWarn)
        tvBrPlan = findViewById(R.id.tvBrPlan)
        val swMerge = findViewById<Switch>(R.id.swBrMerge)
        val swKeep = findViewById<Switch>(R.id.swBrKeep)
        swMerge.isChecked = brMergeAuto
        swKeep.isChecked = brKeepFrames
        swMerge.setOnCheckedChangeListener { _, on ->
            brMergeAuto = on
            if (!on && !brKeepFrames) {
                brKeepFrames = true
                swKeep.isChecked = true
                toastLong("Minimal satu harus aktif: 'Simpan frame asli' dinyalakan")
            }
        }
        swKeep.setOnCheckedChangeListener { _, on ->
            brKeepFrames = on
            if (!on && !brMergeAuto) {
                brMergeAuto = true
                swMerge.isChecked = true
                toastLong("Minimal satu harus aktif: 'Merge otomatis' dinyalakan")
            }
        }
        findViewById<Button>(R.id.btnBrMerge).setOnClickListener { startMerge(false) }
        findViewById<Button>(R.id.btnOpenEditor).setOnClickListener { startActivity(Intent(this, DevelopActivity::class.java)) }

        fun fill(sp: Spinner, labels: List<String>, sel: Int, onPick: (Int) -> Unit) {
            val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
            ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            sp.adapter = ad
            sp.setSelection(sel)
            sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    onPick(position)
                    updateBracketLabels()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        fill(spBrCount, listOf("3 frame", "4 frame", "5 frame"), brCount - 3) { brCount = it + 3 }
        fill(spBrStep, listOf("langkah 0,5 EV", "langkah 1 EV", "langkah 1,5 EV", "langkah 2 EV"), 1) { brStepEv = brStepValues[it] }
        fill(
            spBrWarn,
            listOf("peringatan bila shutter > 1/15 s", "peringatan bila shutter > 1/8 s", "peringatan bila shutter > 1/4 s", "peringatan bila shutter > 1 s", "tanpa peringatan shutter"),
            1
        ) { brWarnNs = brWarnValues[it] }
        rgBrMode.setOnCheckedChangeListener { _, id ->
            brMode = if (id == R.id.rbBrShutter) BracketMode.SHUTTER else BracketMode.AE
            updateBracketLabels()
        }
        updateBracketLabels()
    }

    /** Ringkasan rencana bracket (frame, shutter/EV, catatan, peringatan) di panel Pro. Aman dipanggil dari thread mana pun. */
    private fun updateBracketLabels() {
        runOnUiThread {
            if (!::tvBrPlan.isInitialized) return@runOnUiThread
            btnProBracket.text = "BRACKET ${brCount}x"
            val sb = StringBuilder()
            if (brMode == BracketMode.SHUTTER) {
                val iso = if (pro.aeAuto && lastIso > 0) lastIso else pro.iso
                val exp = if (pro.aeAuto && lastExpNs > 0L) lastExpNs else pro.exposureNs
                val plan = buildBracketPlan(BracketMode.SHUTTER, 0, exp)
                sb.append("Mode Shutter | ISO tetap $iso | tengah ${fmtShutter(exp)}\nShutter: ${plan.exp.joinToString(", ") { fmtShutter(it) }}")
                for (n in plan.notes) sb.append("\n").append(n)
                if (pro.aeAuto) sb.append("\n(AE akan dimatikan; ISO/shutter terakhir dipakai sebagai frame tengah)")
            } else {
                val plan = buildBracketPlan(BracketMode.AE, pro.evIndex, 0L)
                sb.append("Mode AE | EV: ${plan.offsets.joinToString(", ") { f1s(it) }}\n(tidak berubah bila ISO/shutter AE sudah mentok; pakai mode Shutter)")
                for (n in plan.notes) sb.append("\n").append(n)
            }
            tvBrPlan.text = sb.toString()
        }
    }

    /** Matikan AE dan mulai manual dari nilai AE terakhir (dipakai Bracket Shutter). Thread UI. */
    private fun switchToManualFromAe() {
        pro.aeAuto = false
        if (lastIso > 0) pro.iso = lastIso.coerceIn(ranges.isoMin, ranges.isoMax)
        if (lastExpNs > 0L) pro.exposureNs = lastExpNs.coerceIn(ranges.expMinNs, ranges.expMaxNs)
        bindingPro = true
        try {
            swAe.isChecked = false
            sbIso.progress = progressFromIso(pro.iso)
            sbShutter.progress = progressFromExp(pro.exposureNs)
        } finally {
            bindingPro = false
        }
        updateProLabels()
        scheduleProUpdate()
    }

    /** Dipanggil di UI thread oleh tombol BRACKET. */
    private fun startBracket() {
        val device = cameraDevice
        val session = captureSession
        val reader = rawReader
        if (uiMode != UiMode.PRO) return
        if (bracketRunning) {
            log("Bracket masih berjalan")
            return
        }
        if (mergeRunning) {
            toastLong("Merge masih berjalan, tunggu selesai")
            return
        }
        if (device == null || session == null || reader == null) {
            log("Bracket: kamera/sesi belum siap")
            return
        }
        val yuvMode = selectedFormat == ImageFormat.YUV_420_888
        if (!yuvMode && (proSave != ProSave.RAW_DNG || selectedFormat != ImageFormat.RAW10)) {
            toastLong("Bracket butuh format simpan RAW DNG, atau PNG/YUV untuk HP tanpa RAW")
            return
        }
        if (yuvMode && !cvReady) {
            toastLong("Bracket YUV butuh OpenCV, tetapi OpenCV tidak termuat")
            return
        }
        if (previewSurface == null) {
            toastLong("Bracket butuh Preview ON")
            return
        }
        if (afPending) {
            log("Bracket: masih menunggu fokus")
            return
        }
        val mode = brMode
        if (mode == BracketMode.AE) {
            if (ranges.evStep <= 0f) {
                toastLong("Kamera tidak melaporkan langkah EV")
                return
            }
            // AE compensation hanya bekerja saat AE otomatis
            pro.aeAuto = true
            swAe.isChecked = true
        } else if (pro.aeAuto) {
            switchToManualFromAe()
            toastLong("AE dimatikan: ISO ${pro.iso} dan shutter ${fmtShutter(pro.exposureNs)} (nilai AE terakhir) dipakai sebagai frame tengah")
        }
        val plan = buildBracketPlan(mode, pro.evIndex, pro.exposureNs)
        if (plan.offsets.size < 2) {
            toastLong("Bracket hanya menghasilkan ${plan.offsets.size} frame berbeda. ${plan.notes.joinToString(" ")}")
            return
        }
        bracketMode = mode
        bracketOffsets = plan.offsets
        bracketPlan = plan.idx
        bracketPlanExp = plan.exp
        bracketCenter = pro.evIndex
        bracketCenterIso = pro.iso
        bracketCenterExp = pro.exposureNs
        bracketIdx = 0
        bracketRecs.clear()
        synchronized(bracketFrames) { bracketFrames.clear() }
        synchronized(yuvFrames) { yuvFrames.clear() }
        yuvBracket = yuvMode
        lastBracketYuv = yuvMode
        lastBracketExif = exifOrientationOf(candidates[selectedIndex].chars)
        bracketRemaining = 0
        bracketStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        lastBracketStamp = bracketStamp
        lastBracketTag = candidates[selectedIndex].let { it.physicalId ?: it.logicalId }
        lastBracketCalib = (Build.MODEL == "IN2019" && lastBracketTag == "0")
        if (!cvReady && !brKeepFrames) toastLong("OpenCV tidak termuat: merge tidak tersedia, frame asli tetap disimpan")
        bracketRunning = true
        bracketWaitAe = false
        setBracketButtons(false)
        val modeName = if (mode == BracketMode.AE) "AE" else "SHUTTER"
        log("=== BRACKET $modeName mulai: ${plan.offsets.size} frame, offset EV ${plan.offsets.joinToString(", ") { f1s(it) }}" +
            (if (mode == BracketMode.SHUTTER) " | ISO tetap ${pro.iso}, shutter ${plan.exp.joinToString(", ") { fmtShutter(it) }}" else "") +
            ", format ${fmtName(selectedFormat)} ===")
        for (n in plan.notes) log("  catatan: $n")
        if (plan.notes.isNotEmpty()) toastLong(plan.notes.joinToString("\n"))
        bgHandler?.post { bracketSetEv() }
    }

    /** bgHandler: siapkan frame berikutnya. Mode AE: pasang EV lalu tunggu AE stabil. Mode Shutter: pasang shutter lalu langsung tembak. */
    private fun bracketSetEv() {
        if (!bracketRunning) return
        val d = cameraDevice
        val s = captureSession
        if (d == null || s == null) {
            bracketEnd("kamera tertutup")
            return
        }
        val n = bracketSize()
        if (bracketMode == BracketMode.AE) {
            pro.evIndex = bracketPlan[bracketIdx]
            showEvOnSlider()
            bracketSkip = bracketSettleFrames
            bracketWaitAe = true
            log("Bracket ${bracketIdx + 1}/$n: EV idx ${pro.evIndex} (${f1s(pro.evIndex * ranges.evStep)} EV), menunggu AE stabil")
            startPreview(d, s, true)
            bgHandler?.postDelayed(bracketSettleTimeout, bracketSettleTimeoutMs)
        } else {
            pro.iso = bracketCenterIso
            pro.exposureNs = bracketPlanExp[bracketIdx]
            showExpOnSlider()
            bracketWaitAe = true // tanda siap tembak untuk bracketShoot
            log("Bracket ${bracketIdx + 1}/$n: ISO ${pro.iso}, shutter ${fmtShutter(pro.exposureNs)} (${f1s(bracketOffsets[bracketIdx])} EV), manual")
            startPreview(d, s, true)
            bracketShoot("shutter manual")
        }
    }

    /** bgHandler (callback preview, mode AE): hitung frame dengan EV baru, tembak saat AE konvergen. */
    private fun bracketOnPreviewResult(result: TotalCaptureResult) {
        val applied = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
        if (applied != null && applied != pro.evIndex) return // hasil ini masih memakai EV lama
        if (bracketSkip > 0) {
            bracketSkip--
            return
        }
        val st = result.get(CaptureResult.CONTROL_AE_STATE)
        if (st == null || st == CaptureResult.CONTROL_AE_STATE_CONVERGED || st == CaptureResult.CONTROL_AE_STATE_LOCKED) {
            bracketShoot("AE_STATE=$st")
        }
    }

    /** bgHandler: ambil satu frame bracket. Frame pertama mengunci fokus (AF trigger), sisanya langsung. */
    private fun bracketShoot(reason: String) {
        if (!bracketRunning || !bracketWaitAe) return
        bracketWaitAe = false
        bgHandler?.removeCallbacks(bracketSettleTimeout)
        val d = cameraDevice
        val s = captureSession
        val r = rawReader
        if (d == null || s == null || r == null) {
            bracketEnd("kamera tertutup")
            return
        }
        val n = bracketSize()
        bracketRemaining = n - bracketIdx - 1
        log("Bracket: capture frame ${bracketIdx + 1}/$n ($reason)")
        val expMs = (if (bracketMode == BracketMode.SHUTTER) pro.exposureNs else max(lastExpNs, 0L)) / 1_000_000L
        bgHandler?.postDelayed(bracketFrameTimeout, bracketFrameTimeoutMs + 3L * expMs)
        if (bracketIdx == 0) captureProStill(d, s, r) else doProCapture(d, s, r)
    }

    /** Dipanggil dari processProCapture: catat nilai nyata frame ini. */
    private fun bracketRecord(result: TotalCaptureResult) {
        val i = bracketIdx
        val req = if (bracketMode == BracketMode.SHUTTER) bracketPlanExp.getOrElse(i) { 0L } else 0L
        bracketRecs.add(
            BracketRec(
                bracketOffsets.getOrElse(i) { 0f },
                req,
                result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION),
                result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            )
        )
    }

    private fun bracketNameTag(result: TotalCaptureResult): String {
        val n = bracketSize()
        return if (bracketMode == BracketMode.SHUTTER) {
            "_br${bracketIdx + 1}of${n}_sh${offTag(bracketOffsets.getOrElse(bracketIdx) { 0f })}"
        } else {
            val ev = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: bracketPlan.getOrElse(bracketIdx) { 0 }
            "_br${bracketIdx + 1}of${n}_ev${evTag(ev)}"
        }
    }

    /** Dipanggil (thread penyimpan) setelah file frame selesai ditulis. */
    private fun bracketFrameDone() {
        val h = bgHandler ?: return
        h.post {
            if (!bracketRunning) return@post
            h.removeCallbacks(bracketFrameTimeout)
            bracketIdx++
            if (bracketIdx >= bracketSize()) bracketEnd(null) else bracketSetEv()
        }
    }

    /** Akhiri bracket. reason == null berarti selesai normal. */
    private fun bracketEnd(reason: String?) {
        if (!bracketRunning) return
        bracketRunning = false
        bracketWaitAe = false
        bracketRemaining = 0
        bgHandler?.removeCallbacks(bracketSettleTimeout)
        bgHandler?.removeCallbacks(bracketFrameTimeout)
        if (bracketMode == BracketMode.AE) {
            pro.evIndex = bracketCenter
            showEvOnSlider()
        } else {
            pro.iso = bracketCenterIso
            pro.exposureNs = bracketCenterExp
            showExpOnSlider()
        }
        scheduleProUpdate()
        setBracketButtons(true)
        val modeName = if (bracketMode == BracketMode.AE) "AE" else "SHUTTER"
        val sb = StringBuilder()
        sb.append(if (reason == null) "=== BRACKET $modeName selesai" else "=== BRACKET $modeName dibatalkan: $reason")
        sb.append(" (${bracketRecs.size}/${bracketSize()} frame) ===\n")
        val c = bracketRecs.firstOrNull()
        for (r in bracketRecs) {
            val tot = r.iso.toDouble() * r.expNs
            val meas = if (c != null && c.iso > 0 && c.expNs > 0L && tot > 0.0)
                ln(tot / (c.iso.toDouble() * c.expNs)) / ln(2.0) else Double.NaN
            sb.append("  ${f1s(r.offsetEv)} EV (minta) | ISO=${r.iso} shutter=${fmtShutter(r.expNs)}")
            if (r.reqExpNs > 0L) {
                val dev = abs(r.expNs - r.reqExpNs).toDouble() / r.reqExpNs
                sb.append(" (diminta ${fmtShutter(r.reqExpNs)}${if (dev > 0.05) ", HAL MENGUBAH SHUTTER" else ""})")
            } else if (r.evApplied != null) {
                sb.append(" (AE comp terterap ${r.evApplied})")
            }
            sb.append(" | ISO x shutter vs frame tengah: ${f1s(meas)} stop, diharapkan ${f1s(r.offsetEv)}")
            if (!meas.isNaN() && abs(meas - r.offsetEv) > 0.3) sb.append("  <-- rasio eksposur menyimpang")
            sb.append("\n")
        }
        log(sb.toString().trimEnd())
        saveLogToDownloads()
        if (reason == null) {
            toastLong(if (lastBracketYuv) "Bracket YUV selesai: ${bracketRecs.size} frame diambil" else if (brKeepFrames || !cvReady) "Bracket selesai: ${bracketRecs.size} DNG tersimpan" else "Bracket selesai: ${bracketRecs.size} frame diambil")
        } else {
            toastLong("Bracket dibatalkan: $reason")
        }
        if (reason == null && brMergeAuto && cvReady) startMerge(true)
    }

    /** Merge frame bracket terakhir (dari memori) menjadi satu DNG linear 16-bit. Aman dipanggil dari thread mana pun. */
    private fun startMerge(auto: Boolean) {
        if (mergeRunning) {
            toastLong("Merge masih berjalan")
            return
        }
        if (!cvReady) {
            toastLong("OpenCV tidak termuat; merge tidak tersedia")
            return
        }
        if (lastBracketYuv) {
            startYuvMerge(auto)
            return
        }
        val frames = synchronized(bracketFrames) { ArrayList(bracketFrames) }
        if (frames.size < 2) {
            toastLong("Belum ada bracket untuk digabung (minimal 2 frame di memori)")
            return
        }
        mergeRunning = true
        setBracketButtons(false)
        val stamp = lastBracketStamp
        val tag = lastBracketTag
        val useCalib = lastBracketCalib
        Thread({
            val t0 = System.currentTimeMillis()
            try {
                val name = "PRO_${APP_VERSION}_${stamp}_cam${tag}_MERGE_${frames.size}f.dng"
                log("=== MERGE ${if (auto) "otomatis" else "manual"} mulai: ${frames.size} frame -> $name ===")
                var res: BracketMerger.Result? = null
                val uri = saveToDownloads(name, "image/x-adobe-dng") { os ->
                    res = BracketMerger.merge(
                        frames, if (useCalib) BracketMerger.CALIB_M_V2 else null,
                        Build.MANUFACTURER, Build.MODEL, "CameraRawDebug $APP_VERSION merge ${frames.size}f", os
                    ) { msg -> log("  merge: $msg") }
                }
                val r = res
                val sec = (System.currentTimeMillis() - t0) / 1000.0
                if (r != null && r.ok) {
                    DevelopSession.lastMergeUri = uri
                    log("=== MERGE selesai (${f1(sec)} s): $OUT_DIR$name ($uri) | ${r.message} ===")
                    toastLong("Merge selesai (${f1(sec)} s): $name")
                    playSavedSound(true)
                } else {
                    log("=== MERGE gagal: ${r?.message ?: "tanpa hasil"} ===")
                    toastLong("Merge gagal: ${r?.message ?: "tanpa hasil"}")
                    playSavedSound(false)
                }
            } catch (t: Throwable) {
                logE("merge", t)
                toastLong("Merge gagal: ${t.javaClass.simpleName}. Lihat log")
                playSavedSound(false)
            } finally {
                mergeRunning = false
                setBracketButtons(true)
                saveLogToDownloads()
            }
        }, "bracket-merge").start()
    }

    /** Merge bracket jalur YUV (frame di memori, indeks 0 = frame tengah) menjadi DNG linear 16-bit. */
    private fun startYuvMerge(auto: Boolean) {
        val frames = synchronized(yuvFrames) { ArrayList(yuvFrames) }
        if (frames.size < 2) {
            toastLong("Belum ada bracket YUV untuk digabung (minimal 2 frame di memori)")
            return
        }
        mergeRunning = true
        setBracketButtons(false)
        val stamp = lastBracketStamp
        val tag = lastBracketTag
        val orient = lastBracketExif
        Thread({
            val t0 = System.currentTimeMillis()
            try {
                val name = "PRO_${APP_VERSION}_${stamp}_cam${tag}_YUVMERGE_${frames.size}f.dng"
                log("=== MERGE YUV ${if (auto) "otomatis" else "manual"} mulai: ${frames.size} frame -> $name ===")
                var res: BracketMerger.Result? = null
                val uri = saveToDownloads(name, "image/x-adobe-dng") { os ->
                    res = YuvHdrMerger.merge(
                        frames, orient, Build.MANUFACTURER, Build.MODEL,
                        "CameraRawDebug $APP_VERSION YUV merge ${frames.size}f", os
                    ) { msg -> log("  merge: $msg") }
                }
                val r = res
                val sec = (System.currentTimeMillis() - t0) / 1000.0
                if (r != null && r.ok) {
                    DevelopSession.lastMergeUri = uri
                    log("=== MERGE YUV selesai (${f1(sec)} s): $OUT_DIR$name ($uri) | ${r.message} ===")
                    toastLong("Merge YUV selesai (${f1(sec)} s): $name")
                    playSavedSound(true)
                } else {
                    log("=== MERGE YUV gagal: ${r?.message ?: "tanpa hasil"} ===")
                    toastLong("Merge YUV gagal: ${r?.message ?: "tanpa hasil"}")
                    playSavedSound(false)
                }
            } catch (t: Throwable) {
                logE("merge YUV", t)
                toastLong("Merge YUV gagal: ${t.javaClass.simpleName}. Lihat log")
                playSavedSound(false)
            } finally {
                mergeRunning = false
                setBracketButtons(true)
                saveLogToDownloads()
            }
        }, "bracket-merge-yuv").start()
    }

    // =====================================================================
    // Suara penanda: berbunyi setelah file benar-benar selesai ditulis ke penyimpanan
    // =====================================================================
    private val soundHandler = Handler(android.os.Looper.getMainLooper())

    private fun playSavedSound(ok: Boolean) {
        soundHandler.post {
            try {
                val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 100)
                if (ok) {
                    tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 300)      // berhasil: dua nada tinggi
                } else {
                    tg.startTone(android.media.ToneGenerator.TONE_PROP_NACK, 500)     // gagal: nada rendah
                }
                soundHandler.postDelayed({ try { tg.release() } catch (_: Throwable) {} }, 900L)
            } catch (t: Throwable) {
                Log.e(TAG, "playSavedSound gagal", t)
            }
        }
    }

    // =====================================================================
    // Penyimpanan (MediaStore -> Download/CameraRawDebug, tanpa izin storage di API 29+)
    // =====================================================================
    private fun saveToDownloads(name: String, mime: String, writer: (OutputStream) -> Unit): Uri? {
        val resolver = contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var uri: Uri? = null
        resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(name, OUT_DIR), null
        )?.use { c ->
            if (c.moveToFirst()) uri = ContentUris.withAppendedId(collection, c.getLong(0))
        }
        if (uri == null) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, OUT_DIR)
            }
            uri = resolver.insert(collection, values)
        }
        val target = uri ?: throw IOException("MediaStore.insert null untuk $name")
        resolver.openOutputStream(target, "wt")?.use { writer(it) }
            ?: throw IOException("openOutputStream null untuk $name")
        return target
    }

    private fun saveLogToDownloads(): Uri? {
        return try {
            val text = synchronized(logLock) { logBuf.toString() }
            saveToDownloads("camera_debug.log", "text/plain") { os -> os.write(text.toByteArray()) }
        } catch (t: Throwable) {
            Log.e(TAG, "saveLogToDownloads gagal", t)
            null
        }
    }
}
