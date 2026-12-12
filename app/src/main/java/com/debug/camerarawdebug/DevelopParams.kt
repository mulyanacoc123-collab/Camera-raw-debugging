package com.debug.camerarawdebug

import org.json.JSONObject

/** Definisi satu parameter pemrosesan (dipakai UI, preset, dan mesin). */
class ParamDef(
    val key: String,
    val label: String,
    val group: String,
    val min: Float,
    val max: Float,
    val def: Float,
    val step: Float,
    val options: List<String>? = null   // bila ada: ditampilkan sebagai pilihan (nilai = indeks)
)

object DevelopParams {

    const val FORMAT = "CameraRawDebug-preset"

    /** Pita warna HSL: kunci, label, pusat rona (derajat, ruang OKLab). */
    val BANDS = listOf(
        Triple("red", "Merah", 30f), Triple("orange", "Oranye", 60f), Triple("yellow", "Kuning", 105f),
        Triple("green", "Hijau", 145f), Triple("aqua", "Aqua", 195f), Triple("blue", "Biru", 262f),
        Triple("purple", "Ungu", 303f), Triple("magenta", "Magenta", 345f)
    )

    val STYLE_OPTIONS = listOf("Galeri OnePlus (acuan)", "Netral (sRGB)", "Kontras (S kuat)", "Cerah (flagship)", "Kurva kamera (file YUV)")
    val SCALE_OPTIONS = listOf("100%", "75%", "50%", "25%")
    val SCALE_VALUES = floatArrayOf(1.0f, 0.75f, 0.5f, 0.25f)

    val defs: List<ParamDef> = buildDefs()
    val byKey: Map<String, ParamDef> = defs.associateBy { it.key }
    val groups: List<String> = defs.map { it.group }.distinct()

    private fun buildDefs(): List<ParamDef> {
        val l = ArrayList<ParamDef>()
        fun add(key: String, label: String, group: String, min: Float, max: Float, def: Float, step: Float = 1f, options: List<String>? = null) {
            l.add(ParamDef(key, label, group, min, max, def, step, options))
        }
        val cahaya = "Cahaya"
        add("exposure", "Eksposur (EV)", cahaya, -5f, 5f, 0f, 0.05f)
        add("midtones", "Midtone", cahaya, -100f, 100f, 0f)
        add("contrast", "Kontras", cahaya, -100f, 100f, 0f)
        add("highlights", "Highlight", cahaya, -100f, 100f, -10f)
        add("shadows", "Bayangan", cahaya, -100f, 100f, 15f)
        add("whites", "Putih (white point)", cahaya, -100f, 100f, 0f)
        add("blacks", "Hitam (black point)", cahaya, -100f, 100f, 0f)
        add("hdr", "Kompresi rentang (HDR)", cahaya, 0f, 100f, 25f)
        add("dehaze", "Dehaze", cahaya, -100f, 100f, 0f)

        val presence = "Presence"
        add("texture", "Tekstur (detail halus)", presence, -100f, 100f, 0f)
        add("clarity", "Clarity (kontras tengah)", presence, -100f, 100f, 0f)

        val warna = "Warna"
        add("temp", "Suhu warna (biru-kuning)", warna, -100f, 100f, 0f)
        add("tint", "Tint (hijau-magenta)", warna, -100f, 100f, 0f)
        add("vibrance", "Vibrance", warna, -100f, 100f, 10f)
        add("saturation", "Saturasi", warna, -100f, 100f, 0f)
        add("shadow_chroma", "Redam warna di bayangan", warna, 0f, 100f, 60f)
        add("hl_neutral", "Netralkan warna highlight", warna, 0f, 100f, 60f)

        for ((k, n, _) in BANDS) {
            val g = "HSL: $n"
            add("hue_$k", "Hue", g, -100f, 100f, 0f)
            add("sat_$k", "Saturasi", g, -100f, 100f, 0f)
            add("lum_$k", "Luminans", g, -100f, 100f, 0f)
        }

        val grade = "Color grading"
        add("grade_sh_hue", "Bayangan: rona (derajat)", grade, 0f, 360f, 0f)
        add("grade_sh_sat", "Bayangan: jumlah", grade, 0f, 100f, 0f)
        add("grade_mid_hue", "Midtone: rona (derajat)", grade, 0f, 360f, 0f)
        add("grade_mid_sat", "Midtone: jumlah", grade, 0f, 100f, 0f)
        add("grade_hi_hue", "Highlight: rona (derajat)", grade, 0f, 360f, 0f)
        add("grade_hi_sat", "Highlight: jumlah", grade, 0f, 100f, 0f)
        add("grade_balance", "Keseimbangan", grade, -100f, 100f, 0f)

        val detail = "Detail"
        add("sharp_amount", "Penajaman: jumlah", detail, 0f, 150f, 40f)
        add("sharp_radius", "Penajaman: radius (px)", detail, 0.4f, 3.0f, 1.0f, 0.1f)
        add("sharp_detail", "Penajaman: detail halus", detail, 0f, 100f, 30f)
        add("sharp_mask", "Penajaman: masking tepi", detail, 0f, 100f, 30f)
        add("nr_luma", "Derau luma", detail, 0f, 100f, 25f)
        add("nr_chroma", "Derau warna", detail, 0f, 100f, 50f)
        add("chroma_detail", "Jaga tepi warna", detail, 0f, 100f, 60f)

        val efek = "Efek"
        add("vignette", "Vinyet", efek, -100f, 100f, 0f)
        add("vignette_feather", "Vinyet: kelembutan", efek, 0f, 100f, 50f)
        add("grain", "Grain", efek, 0f, 100f, 0f)

        val gaya = "Gaya & output"
        add("style", "Gaya kurva tone", gaya, 0f, 4f, 0f, 1f, STYLE_OPTIONS)
        add("out_quality", "Kualitas JPEG", gaya, 50f, 100f, 95f)
        add("out_scale", "Ukuran ekspor", gaya, 0f, 3f, 0f, 1f, SCALE_OPTIONS)
        return l
    }

    fun defaults(): HashMap<String, Float> {
        val m = HashMap<String, Float>()
        for (d in defs) m[d.key] = d.def
        return m
    }

    /** Preset bawaan: hanya parameter yang berbeda dari bawaan. */
    val builtinPresets: List<Pair<String, Map<String, Float>>> = listOf(
        "Bawaan (seimbang)" to emptyMap(),
        "Netral" to mapOf("style" to 1f, "hdr" to 0f, "vibrance" to 0f, "shadows" to 0f, "highlights" to 0f, "sharp_amount" to 20f),
        "Pop daun dan langit" to mapOf(
            "vibrance" to 35f, "saturation" to 8f, "clarity" to 20f, "sat_green" to 30f, "sat_blue" to 25f,
            "hue_green" to -8f, "sat_aqua" to 15f
        ),
        "HDR kuat" to mapOf(
            "hdr" to 65f, "highlights" to -55f, "shadows" to 45f, "clarity" to 20f, "texture" to 15f, "dehaze" to 10f,
            "vibrance" to 20f
        ),
        "Malam bersih" to mapOf(
            "shadows" to 35f, "nr_luma" to 55f, "nr_chroma" to 70f, "shadow_chroma" to 80f, "sharp_amount" to 30f
        ),
        "Kontras tinggi" to mapOf("style" to 2f, "contrast" to 25f, "blacks" to -15f, "clarity" to 15f),
        "Hitam putih" to mapOf("saturation" to -100f, "vibrance" to 0f, "contrast" to 25f, "style" to 2f, "clarity" to 15f)
    )

    fun toJson(name: String, values: Map<String, Float>): JSONObject {
        val o = JSONObject()
        o.put("format", FORMAT)
        o.put("version", 1)
        o.put("name", name)
        val p = JSONObject()
        for (d in defs) p.put(d.key, (values[d.key] ?: d.def).toDouble())
        o.put("params", p)
        return o
    }

    /** Parameter tak dikenal diabaikan; yang hilang memakai bawaan; nilai dijepit ke rentangnya. */
    fun fromJson(o: JSONObject): Pair<String, Map<String, Float>>? {
        if (o.optString("format") != FORMAT) return null
        val p = o.optJSONObject("params") ?: return null
        val m = HashMap<String, Float>()
        for (d in defs) {
            if (p.has(d.key)) m[d.key] = p.optDouble(d.key, d.def.toDouble()).toFloat().coerceIn(d.min, d.max)
        }
        return Pair(o.optString("name", "Preset"), m)
    }
}
