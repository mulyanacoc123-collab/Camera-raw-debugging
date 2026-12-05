# Camera RAW Debug v0.11

Aplikasi Camera2 (Kotlin) untuk OnePlus 8 dengan dua menu (tombol di bagian atas layar):

1. **DEBUGGING MODE** - fitur v0.7: preview, log real-time, pilihan format (RAW/YUV/JPEG), mode capture, uji otomatis, analisis kolom buffer.
2. **PRO CAMERA UI** - viewfinder bersih + kontrol manual (ISO, shutter, fokus manual, EV -2..+2, white balance, NR_OFF, EDGE_OFF).
   Simpan sebagai **PNG** (dari YUV_420_888, memperhatikan rowStride), **Linear DNG** (penulis DNG sendiri) atau **JPEG 100%**.

## Build tanpa Codespaces (hemat limit)
Push ke `main` -> tab **Actions** -> run "Build APK" -> unduh artifact (berisi app-debug.apk).

## Build di Codespaces
Codespace baru menyiapkan JDK 17 + Android SDK + Gradle wrapper otomatis (`.devcontainer`). Lalu `./scripts/build.sh` -> `dist/app-debug.apk`.

## Output di HP
Folder `Download/CameraRawDebug/`: `PRO_v0.11_<waktu>_cam<id>.png|.dng|.jpg`, `camera_debug.log`, dan file uji dari menu Debug.
