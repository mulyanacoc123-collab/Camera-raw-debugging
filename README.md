# Camera RAW Debug v0.13

Aplikasi Camera2 (Kotlin) untuk OnePlus 8 dengan dua menu (tombol di bagian atas layar):

1. **DEBUGGING MODE** - fitur v0.7: preview, log real-time, pilihan format (RAW/YUV/JPEG), mode capture, uji otomatis, analisis kolom buffer.
2. **PRO CAMERA UI** - viewfinder bersih + kontrol manual (ISO, shutter, fokus manual, EV -2..+2, white balance, NR_OFF, EDGE_OFF).
   Simpan sebagai **PNG** (dari YUV_420_888, memperhatikan rowStride), **Linear DNG** (penulis DNG sendiri) atau **JPEG 100%**.

## Build tanpa Codespaces (hemat limit)
Push ke `main` -> tab **Actions** -> run "Build APK" -> unduh artifact (berisi app-debug.apk).

## Build di Codespaces
Codespace baru menyiapkan JDK 17 + Android SDK + Gradle wrapper otomatis (`.devcontainer`). Lalu `./scripts/build.sh` -> `dist/app-debug.apk`.

## Output di HP
Folder `Download/CameraRawDebug/`: `PRO_v0.13_<waktu>_cam<id>.png|.dng|.jpg`, `camera_debug.log`, dan file uji dari menu Debug.

## v0.13: Bracket AE (eksperimen)

Menu Pro, format simpan RAW DNG, Preview ON: tombol **BRACKET 3x** mengambil 3 frame RAW10 dengan AE compensation
berbeda (frame tengah = EV slider saat ini, lalu -1 EV, lalu +1 EV), masing-masing disimpan sebagai DNG.
Nama file: `PRO_RAW10_v0.13_<waktu>_cam<id>_br<n>of3_ev<m|p><indeks>_iso<ISO>_<ms>ms.dng`
(`m` = minus, `p` = plus; indeks dalam langkah EV kamera, sekitar 0,17 EV per langkah).
Ringkasan di log: ISO x shutter tiap frame dibanding frame tengah (terukur vs diharapkan).
Belum ada merge; ini hanya untuk membuktikan AE compensation berpengaruh di ultrawide.
