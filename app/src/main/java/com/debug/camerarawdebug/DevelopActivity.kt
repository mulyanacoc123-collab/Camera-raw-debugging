package com.debug.camerarawdebug

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Editor foto (v0.16): membuka DNG hasil merge atau DNG satu frame buatan aplikasi, lalu memproses dengan slider
 * selengkap Lightroom/GCam (cahaya, presence, warna, HSL, color grading, detail, efek) dan menyimpan JPEG 8-bit
 * atau PNG 16-bit. Preset bisa disimpan, dihapus, diekspor, dan diimpor (JSON).
 */
class DevelopActivity : Activity() {

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val REQ_DNG = 41
    private val REQ_PRESET = 42
    private val PRESET_DIR_DOWNLOAD = "Download/CameraRawDebug/presets/"
    private val OUT = "Download/CameraRawDebug/"

    private var source: DevelopEngine.Source? = null
    private var previewCam: Mat? = null
    private var autoEv = 0f
    private val values = DevelopParams.defaults()
    private val seekMap = HashMap<String, SeekBar>()
    private val labelMap = HashMap<String, TextView>()
    private val spinMap = HashMap<String, Spinner>()
    private var updatingUi = false
    @Volatile private var showBefore = false

    private lateinit var iv: ImageView
    private lateinit var tvStatus: TextView
    private lateinit var spPreset: Spinner
    private lateinit var btnBefore: Button
    private lateinit var btnRes: Button
    private lateinit var tvZoom: TextView
    private lateinit var scaleDet: ScaleGestureDetector
    private lateinit var gestDet: GestureDetector

    // v0.16.2: zoom pratinjau. zoom = kelipatan dari "pas layar"; (zcx, zcy) = titik tengah tampilan pada gambar (0..1).
    private val previewSizes = intArrayOf(900, 1600, 2400)
    private var previewIdx = 0
    private var zoom = 1f
    private var zcx = 0.5f
    private var zcy = 0.5f
    private var bmpW = 0
    private var bmpH = 0
    @Volatile private var srcLong = 0

    private val exec = Executors.newSingleThreadExecutor()
    private val renderLock = Any()
    private var rendering = false
    private var dirty = false

    private class PresetEntry(val name: String, val builtin: Boolean)
    private var presetEntries: List<PresetEntry> = emptyList()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun status(msg: String) {
        runOnUiThread { tvStatus.text = msg }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            OpenCVLoader.initLocal()
        } catch (t: Throwable) {
            // dilaporkan lewat status di bawah bila pemrosesan gagal
        }
        buildUi()
        refreshPresetSpinner(null)
        val m = DevelopSession.lastMergeUri
        val d = DevelopSession.lastDngUri
        if (m != null) loadUri(m, "merge") else if (d != null) loadUri(d, "frame") else status("Pilih sumber foto (tombol Sumber).")
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.execute {
            previewCam?.release()
            source?.cam16?.release()
        }
        exec.shutdown()
    }

    // ------------------------------------------------------------------ UI

    private fun row(): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        return r
    }

    private fun addBtn(parent: LinearLayout, text: String, weight: Float = 1f, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 11f
        b.setOnClickListener { onClick() }
        parent.addView(b, LinearLayout.LayoutParams(0, WRAP, weight))
        return b
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF101010.toInt())

        val bar = row()
        addBtn(bar, "Sumber") { chooseSource() }
        addBtn(bar, "Auto") { autoAll() }
        addBtn(bar, "Reset") {
            applyValues(emptyMap())
            spPreset.setSelection(0)
        }
        btnBefore = addBtn(bar, "Sebelum") {
            showBefore = !showBefore
            btnBefore.text = if (showBefore) "Sesudah" else "Sebelum"
            requestRender()
        }
        addBtn(bar, "Tutup") { finish() }
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))

        iv = ImageView(this)
        iv.scaleType = ImageView.ScaleType.MATRIX
        iv.setBackgroundColor(0xFF000000.toInt())
        setupZoomGestures()
        iv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyZoom() }

        val frame = FrameLayout(this)
        frame.addView(iv, FrameLayout.LayoutParams(MATCH, MATCH))
        fun smallBtn(text: String, onClick: () -> Unit): Button {
            val b = Button(this)
            b.text = text
            b.isAllCaps = false
            b.textSize = 10f
            b.minHeight = 0
            b.minimumHeight = 0
            b.setPadding(dp(8), dp(2), dp(8), dp(2))
            b.alpha = 0.85f
            b.setOnClickListener { onClick() }
            return b
        }
        val ov = LinearLayout(this)
        ov.orientation = LinearLayout.HORIZONTAL
        btnRes = smallBtn("Pratinjau ${previewSizes[previewIdx]}") { cyclePreviewSize() }
        val btnFit = smallBtn("Pas layar") {
            zoom = 1f
            zcx = 0.5f
            zcy = 0.5f
            applyZoom()
        }
        tvZoom = TextView(this)
        tvZoom.textSize = 11f
        tvZoom.setTextColor(0xFFFFFFFF.toInt())
        tvZoom.setBackgroundColor(0x99000000.toInt())
        tvZoom.gravity = Gravity.CENTER_VERTICAL
        ov.addView(btnRes, LinearLayout.LayoutParams(WRAP, dp(32)))
        ov.addView(btnFit, LinearLayout.LayoutParams(WRAP, dp(32)))
        ov.addView(tvZoom, LinearLayout.LayoutParams(WRAP, dp(32)))
        frame.addView(ov, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START))
        // pratinjau = separuh tinggi layar yang tersisa, separuh lainnya untuk preset + slider
        root.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))

        tvStatus = TextView(this)
        tvStatus.textSize = 10f
        tvStatus.setTextColor(0xFFAAAAAA.toInt())
        tvStatus.setPadding(dp(6), dp(2), dp(6), dp(2))
        root.addView(tvStatus, LinearLayout.LayoutParams(MATCH, WRAP))

        val lower = LinearLayout(this)
        lower.orientation = LinearLayout.VERTICAL
        root.addView(lower, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val pr = row()
        spPreset = Spinner(this)
        pr.addView(spPreset, LinearLayout.LayoutParams(0, WRAP, 1.5f))
        addBtn(pr, "Simpan") { savePresetDialog() }
        addBtn(pr, "Hapus") { deletePreset() }
        addBtn(pr, "Ekspor") { exportPresetDialog() }
        addBtn(pr, "Impor") { importPreset() }
        lower.addView(pr, LinearLayout.LayoutParams(MATCH, WRAP))
        spPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position <= 0) return
                val e = presetEntries.getOrNull(position - 1) ?: return
                val m = loadPresetValues(e)
                if (m != null) applyValues(m)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val scroll = ScrollView(this)
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(8), dp(4), dp(8), dp(16))
        buildSliders(panel)
        scroll.addView(panel, ViewGroup.LayoutParams(MATCH, WRAP))
        lower.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val bt = row()
        addBtn(bt, "Simpan JPEG") { exportImage(false) }
        addBtn(bt, "Simpan PNG 16-bit") { exportImage(true) }
        root.addView(bt, LinearLayout.LayoutParams(MATCH, WRAP))
        setContentView(root)
    }

    // ------------------------------------------------------------------ zoom

    private fun setupZoomGestures() {
        scaleDet = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAbout(detector.focusX, detector.focusY, zoom * detector.scaleFactor)
                return true
            }
        })
        gestDet = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (scaleDet.isInProgress) return true
                val s = fitScale() * zoom
                if (s <= 0f || bmpW <= 0 || bmpH <= 0) return true
                zcx += distanceX / (s * bmpW)
                zcy += distanceY / (s * bmpH)
                applyZoom()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                zoomAbout(e.x, e.y, if (zoom > 1.5f) 1f else 4f)
                return true
            }
        })
        iv.setOnTouchListener { _, ev ->
            scaleDet.onTouchEvent(ev)
            gestDet.onTouchEvent(ev)
            true
        }
    }

    private fun fitScale(): Float {
        if (bmpW <= 0 || bmpH <= 0 || iv.width <= 0 || iv.height <= 0) return 0f
        return min(iv.width.toFloat() / bmpW, iv.height.toFloat() / bmpH)
    }

    /** Ubah zoom dengan titik (fx, fy) di layar tetap berada di atas titik gambar yang sama. */
    private fun zoomAbout(fx: Float, fy: Float, newZoom: Float) {
        val fit = fitScale()
        if (fit <= 0f) return
        val z2 = newZoom.coerceIn(1f, 12f)
        val s1 = fit * zoom
        val s2 = fit * z2
        val vw = iv.width.toFloat()
        val vh = iv.height.toFloat()
        val ix = zcx * bmpW + (fx - vw / 2f) / s1
        val iy = zcy * bmpH + (fy - vh / 2f) / s1
        zcx = (ix - (fx - vw / 2f) / s2) / bmpW
        zcy = (iy - (fy - vh / 2f) / s2) / bmpH
        zoom = z2
        applyZoom()
    }

    private fun applyZoom() {
        val fit = fitScale()
        if (fit <= 0f) return
        val s = fit * zoom
        val vw = iv.width.toFloat()
        val vh = iv.height.toFloat()
        val hw = vw / (2f * s * bmpW)
        val hh = vh / (2f * s * bmpH)
        zcx = if (hw >= 0.5f) 0.5f else zcx.coerceIn(hw, 1f - hw)
        zcy = if (hh >= 0.5f) 0.5f else zcy.coerceIn(hh, 1f - hh)
        val m = Matrix()
        m.setScale(s, s)
        m.postTranslate(vw / 2f - zcx * bmpW * s, vh / 2f - zcy * bmpH * s)
        iv.imageMatrix = m
        val d = iv.drawable
        if (d is BitmapDrawable) d.paint.isFilterBitmap = s < 1.5f   // zoom besar: piksel apa adanya, bukan dihaluskan
        iv.invalidate()
        val sl = srcLong
        val pct = if (sl > 0) s * max(bmpW, bmpH) / sl * 100f else 0f
        tvZoom.text = String.format(Locale.US, " %.1fx | %.0f%% dari sumber ", zoom, pct)
    }

    private fun cyclePreviewSize() {
        if (source == null) {
            toast("Belum ada foto dimuat")
            return
        }
        previewIdx = (previewIdx + 1) % previewSizes.size
        val n = previewSizes[previewIdx]
        btnRes.text = "Pratinjau $n"
        status("Menyiapkan pratinjau $n px ...")
        exec.execute {
            try {
                val src = source ?: return@execute
                val cam = DevelopEngine.prepare(src, n)
                val old = previewCam
                previewCam = cam
                old?.release()
                renderOnce()
            } catch (t: Throwable) {
                status("Gagal menyiapkan pratinjau: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun fmt(d: ParamDef, v: Float): String {
        if (d.options != null) return d.options[v.toInt().coerceIn(0, d.options.size - 1)]
        return if (d.step >= 1f) v.toInt().toString() else String.format(Locale.US, "%.2f", v)
    }

    private fun labelText(d: ParamDef, v: Float): String =
        "${d.label}: ${fmt(d, v)}" + (if (v != d.def) "  *" else "")

    private fun buildSliders(panel: LinearLayout) {
        val openGroups = setOf("Cahaya", "Warna", "Detail")
        for (group in DevelopParams.groups) {
            val container = LinearLayout(this)
            container.orientation = LinearLayout.VERTICAL
            val open = group in openGroups
            container.visibility = if (open) View.VISIBLE else View.GONE
            val header = TextView(this)
            header.text = (if (open) "[-] " else "[+] ") + group
            header.textSize = 14f
            header.setTextColor(0xFF88CCFF.toInt())
            header.setPadding(0, dp(10), 0, dp(4))
            header.setOnClickListener {
                val show = container.visibility != View.VISIBLE
                container.visibility = if (show) View.VISIBLE else View.GONE
                header.text = (if (show) "[-] " else "[+] ") + group
            }
            panel.addView(header)
            panel.addView(container)

            for (d in DevelopParams.defs) {
                if (d.group != group) continue
                val lab = TextView(this)
                lab.setTextColor(0xFFDDDDDD.toInt())
                lab.textSize = 12f
                lab.text = labelText(d, d.def)
                lab.setOnLongClickListener {
                    setOneValue(d, d.def)
                    true
                }
                labelMap[d.key] = lab
                container.addView(lab)
                if (d.options != null) {
                    val sp = Spinner(this)
                    val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, d.options)
                    ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                    sp.adapter = ad
                    sp.setSelection(d.def.toInt())
                    sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                            if (updatingUi) return
                            synchronized(values) { values[d.key] = position.toFloat() }
                            lab.text = labelText(d, position.toFloat())
                            requestRender()
                        }

                        override fun onNothingSelected(parent: AdapterView<*>?) {}
                    }
                    spinMap[d.key] = sp
                    container.addView(sp)
                } else {
                    val sb = SeekBar(this)
                    sb.max = Math.round((d.max - d.min) / d.step)
                    sb.progress = Math.round((d.def - d.min) / d.step)
                    sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                            if (updatingUi) return
                            val v = (d.min + progress * d.step).coerceIn(d.min, d.max)
                            synchronized(values) { values[d.key] = v }
                            lab.text = labelText(d, v)
                            requestRender()
                        }

                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) {}
                    })
                    seekMap[d.key] = sb
                    container.addView(sb)
                }
            }
        }
    }

    private fun setOneValue(d: ParamDef, v: Float) {
        updatingUi = true
        try {
            synchronized(values) { values[d.key] = v }
            seekMap[d.key]?.progress = Math.round((v - d.min) / d.step)
            spinMap[d.key]?.setSelection(v.toInt())
            labelMap[d.key]?.text = labelText(d, v)
        } finally {
            updatingUi = false
        }
        requestRender()
    }

    /** Semua parameter = bawaan, lalu timpa dengan map. */
    private fun applyValues(map: Map<String, Float>) {
        updatingUi = true
        try {
            for (d in DevelopParams.defs) {
                val v = (map[d.key] ?: d.def).coerceIn(d.min, d.max)
                synchronized(values) { values[d.key] = v }
                seekMap[d.key]?.progress = Math.round((v - d.min) / d.step)
                spinMap[d.key]?.setSelection(v.toInt())
                labelMap[d.key]?.text = labelText(d, v)
            }
        } finally {
            updatingUi = false
        }
        requestRender()
    }

    private fun autoAll() {
        applyValues(if (source?.camResp != null) mapOf("style" to 4f) else emptyMap())
        spPreset.setSelection(0)
        toast("Eksposur otomatis dan pengaturan bawaan diterapkan")
    }

    // -------------------------------------------------------------- sumber

    private fun chooseSource() {
        val items = arrayOf("Hasil merge terakhir", "DNG terakhir (satu frame)", "Buka file DNG...")
        AlertDialog.Builder(this).setTitle("Sumber foto").setItems(items) { _, which ->
            when (which) {
                0 -> {
                    val u = DevelopSession.lastMergeUri
                    if (u != null) loadUri(u, "merge") else toast("Belum ada hasil merge pada sesi ini")
                }
                1 -> {
                    val u = DevelopSession.lastDngUri
                    if (u != null) loadUri(u, "frame") else toast("Belum ada DNG pada sesi ini")
                }
                else -> {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    i.addCategory(Intent.CATEGORY_OPENABLE)
                    i.type = "*/*"
                    startActivityForResult(i, REQ_DNG)
                }
            }
        }.show()
    }

    private fun loadUri(uri: Uri, label: String) {
        status("Memuat $label ...")
        exec.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IOException("Tidak bisa membuka berkas")
                val src = MiniDng.parse(bytes, label)
                val tiny = DevelopEngine.prepare(src, 400)
                val ae = DevelopEngine.autoEv(tiny, src)
                tiny.release()
                val cam = DevelopEngine.prepare(src, previewSizes[previewIdx])
                val oldCam = previewCam
                val oldSrc = source
                source = src
                previewCam = cam
                autoEv = ae
                srcLong = max(src.cam16.cols(), src.cam16.rows())
                val yuvLook = src.camResp != null
                runOnUiThread {
                    zoom = 1f
                    zcx = 0.5f
                    zcy = 0.5f
                    // file hasil merge YUV: pakai gaya "Kurva kamera"; file lain: kembali ke gaya bawaan bila gaya itu terpilih
                    if (yuvLook) applyValues(mapOf("style" to 4f))
                    else if (synchronized(values) { values["style"] } == 4f) applyValues(emptyMap())
                }
                oldCam?.release()
                oldSrc?.cam16?.release()
                status("$label dimuat: ${src.cam16.cols()}x${src.cam16.rows()}, EV otomatis ${String.format(Locale.US, "%+.2f", ae)}")
                renderOnce()
            } catch (t: Throwable) {
                status("Gagal memuat: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == REQ_DNG) {
            loadUri(uri, "berkas")
        } else if (requestCode == REQ_PRESET) {
            try {
                val text = contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
                    ?: throw IOException("Tidak bisa membaca berkas")
                val parsed = DevelopParams.fromJson(JSONObject(text))
                if (parsed == null) {
                    toast("Berkas ini bukan preset Camera RAW Debug")
                    return
                }
                val name = uniqueName(parsed.first)
                writeUserPreset(name, parsed.second)
                refreshPresetSpinner(name)
                applyValues(parsed.second)
                toast("Preset '$name' diimpor")
            } catch (t: Throwable) {
                toast("Impor gagal: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    // -------------------------------------------------------------- render

    private fun requestRender() {
        synchronized(renderLock) {
            if (rendering) {
                dirty = true
                return
            }
            rendering = true
        }
        exec.execute { renderLoop() }
    }

    /** Dijalankan di thread exec saja. */
    private fun renderOnce() {
        synchronized(renderLock) {
            if (rendering) {
                dirty = true
                return
            }
            rendering = true
        }
        renderLoop()
    }

    private fun renderLoop() {
        try {
            var again = true
            while (again) {
                val src = source
                val cam = previewCam
                if (src == null || cam == null) {
                    again = false
                    continue
                }
                val p: Map<String, Float> = if (showBefore) DevelopParams.defaults() else synchronized(values) { HashMap(values) }
                val t0 = System.currentTimeMillis()
                val rgb = DevelopEngine.render(cam, src, p, autoEv)
                DevelopEngine.finish(rgb, p, false)
                val bmp: Bitmap = DevelopEngine.toBitmap(rgb, src.orientation)
                val ms = System.currentTimeMillis() - t0
                runOnUiThread {
                    iv.setImageBitmap(bmp)
                    bmpW = bmp.width
                    bmpH = bmp.height
                    applyZoom()
                    tvStatus.text = "${src.label} | preview ${bmp.width}x${bmp.height} | ${ms} ms | EV otomatis ${String.format(Locale.US, "%+.2f", autoEv)}" +
                        (if (showBefore) " | (menampilkan pengaturan bawaan)" else "")
                }
                synchronized(renderLock) {
                    if (dirty) {
                        dirty = false
                    } else {
                        again = false
                    }
                }
            }
        } catch (t: Throwable) {
            status("Render gagal: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            synchronized(renderLock) {
                rendering = false
                dirty = false
            }
        }
    }

    // ------------------------------------------------------------- ekspor

    private fun saveBytes(name: String, mime: String, relPath: String, data: ByteArray): Uri {
        val resolver = contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var uri: Uri? = null
        resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(name, relPath), null
        )?.use { c ->
            if (c.moveToFirst()) uri = ContentUris.withAppendedId(collection, c.getLong(0))
        }
        if (uri == null) {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            }
            uri = resolver.insert(collection, v)
        }
        val target = uri ?: throw IOException("MediaStore.insert null untuk $name")
        resolver.openOutputStream(target, "wt")?.use { it.write(data) }
            ?: throw IOException("openOutputStream null untuk $name")
        return target
    }

    private fun exportImage(png: Boolean) {
        if (source == null) {
            toast("Pilih sumber foto dulu")
            return
        }
        val snap = synchronized(values) { HashMap(values) }
        toast("Memproses resolusi penuh, tunggu sebentar...")
        exec.execute {
            try {
                val src = source ?: return@execute
                val idx = (snap["out_scale"] ?: 0f).toInt().coerceIn(0, DevelopParams.SCALE_VALUES.size - 1)
                val full = max(src.cam16.cols(), src.cam16.rows())
                val longSide = if (idx == 0) 0 else (full * DevelopParams.SCALE_VALUES[idx]).toInt()
                val t0 = System.currentTimeMillis()
                val cam = DevelopEngine.prepare(src, longSide)
                val rgb = DevelopEngine.render(cam, src, snap, autoEv)
                cam.release()
                DevelopEngine.finish(rgb, snap, !png)
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val name: String
                val bytes: ByteArray
                if (png) {
                    bytes = DevelopEngine.encodePng16(rgb, src.orientation)
                    name = "EDIT_${src.label}_$stamp.png"
                } else {
                    bytes = DevelopEngine.encodeJpeg(rgb, src.orientation, (snap["out_quality"] ?: 95f).toInt())
                    name = "EDIT_${src.label}_$stamp.jpg"
                }
                saveBytes(name, if (png) "image/png" else "image/jpeg", OUT, bytes)
                val sec = (System.currentTimeMillis() - t0) / 1000.0
                toast("Disimpan: ${OUT}$name (${String.format(Locale.US, "%.1f", sec)} s, ${bytes.size / 1024} KB)")
            } catch (t: Throwable) {
                toast("Ekspor gagal: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    // -------------------------------------------------------------- preset

    private fun presetDir(): File {
        val base = getExternalFilesDir(null) ?: filesDir
        val d = File(base, "presets")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun sanitize(name: String): String {
        val s = name.trim().replace(Regex("[^A-Za-z0-9 _-]"), "_")
        return if (s.isEmpty()) "preset" else s.take(40)
    }

    private fun userPresetNames(): List<String> =
        (presetDir().listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
            .map { it.name.removeSuffix(".json") }.sorted()

    private fun uniqueName(name: String): String {
        val base = sanitize(name)
        val existing = userPresetNames().toSet() + DevelopParams.builtinPresets.map { it.first }
        if (base !in existing) return base
        var i = 2
        while ("$base $i" in existing) i++
        return "$base $i"
    }

    private fun writeUserPreset(name: String, vals: Map<String, Float>) {
        val o = DevelopParams.toJson(name, vals)
        File(presetDir(), sanitize(name) + ".json").writeText(o.toString(2), Charsets.UTF_8)
    }

    private fun refreshPresetSpinner(select: String?) {
        val entries = ArrayList<PresetEntry>()
        for (b in DevelopParams.builtinPresets) entries.add(PresetEntry(b.first, true))
        for (u in userPresetNames()) entries.add(PresetEntry(u, false))
        presetEntries = entries
        val labels = ArrayList<String>()
        labels.add("Preset...")
        for (e in entries) labels.add(if (e.builtin) e.name else "* ${e.name}")
        val ad = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spPreset.adapter = ad
        var pos = 0
        if (select != null) {
            val i = entries.indexOfFirst { !it.builtin && it.name == select }
            if (i >= 0) pos = i + 1
        }
        spPreset.setSelection(pos, false)
    }

    private fun loadPresetValues(e: PresetEntry): Map<String, Float>? {
        if (e.builtin) return DevelopParams.builtinPresets.firstOrNull { it.first == e.name }?.second
        return try {
            val txt = File(presetDir(), sanitize(e.name) + ".json").readText(Charsets.UTF_8)
            DevelopParams.fromJson(JSONObject(txt))?.second
        } catch (t: Throwable) {
            toast("Preset tidak terbaca: ${t.message}")
            null
        }
    }

    private fun currentPresetName(): String {
        val pos = spPreset.selectedItemPosition
        return presetEntries.getOrNull(pos - 1)?.name ?: "preset"
    }

    private fun askName(title: String, initial: String, onOk: (String) -> Unit) {
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_TEXT
        et.setText(initial)
        AlertDialog.Builder(this).setTitle(title).setView(et)
            .setPositiveButton("OK") { _, _ -> onOk(et.text.toString()) }
            .setNegativeButton("Batal", null).show()
    }

    private fun savePresetDialog() {
        askName("Simpan preset sebagai", "") { raw ->
            val name = sanitize(raw)
            if (DevelopParams.builtinPresets.any { it.first == name }) {
                toast("Nama itu dipakai preset bawaan; pilih nama lain")
                return@askName
            }
            val snap = synchronized(values) { HashMap(values) }
            try {
                writeUserPreset(name, snap)
                refreshPresetSpinner(name)
                toast("Preset '$name' disimpan")
            } catch (t: Throwable) {
                toast("Gagal menyimpan preset: ${t.message}")
            }
        }
    }

    private fun deletePreset() {
        val pos = spPreset.selectedItemPosition
        val e = presetEntries.getOrNull(pos - 1)
        if (e == null || e.builtin) {
            toast("Pilih preset buatan sendiri (bertanda *) untuk dihapus")
            return
        }
        AlertDialog.Builder(this).setTitle("Hapus preset '${e.name}'?")
            .setPositiveButton("Hapus") { _, _ ->
                File(presetDir(), sanitize(e.name) + ".json").delete()
                refreshPresetSpinner(null)
            }.setNegativeButton("Batal", null).show()
    }

    private fun exportPresetDialog() {
        askName("Ekspor pengaturan saat ini sebagai", currentPresetName()) { raw ->
            val name = sanitize(raw)
            val snap = synchronized(values) { HashMap(values) }
            exec.execute {
                try {
                    val json = DevelopParams.toJson(name, snap).toString(2).toByteArray(Charsets.UTF_8)
                    saveBytes("$name.json", "application/json", PRESET_DIR_DOWNLOAD, json)
                    toast("Preset diekspor: ${PRESET_DIR_DOWNLOAD}$name.json")
                } catch (t: Throwable) {
                    toast("Ekspor preset gagal: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun importPreset() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, REQ_PRESET)
    }
}
