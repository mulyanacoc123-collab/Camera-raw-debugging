# Camera RAW Debug v0.16

Aplikasi Camera2 (Kotlin) untuk OnePlus 8 dengan dua menu (tombol di bagian atas layar):

1. **DEBUGGING MODE** - fitur v0.7: preview, log real-time, pilihan format (RAW/YUV/JPEG), mode capture, uji otomatis, analisis kolom buffer.
2. **PRO CAMERA UI** - viewfinder bersih + kontrol manual (ISO, shutter, fokus manual, EV -2..+2, white balance, NR_OFF, EDGE_OFF).
   Simpan sebagai **PNG** (dari YUV_420_888, memperhatikan rowStride), **Linear DNG** (penulis DNG sendiri) atau **JPEG 100%**.

## Build tanpa Codespaces (hemat limit)
Push ke `main` -> tab **Actions** -> run "Build APK" -> unduh artifact (berisi app-debug.apk).

## Build di Codespaces
Codespace baru menyiapkan JDK 17 + Android SDK + Gradle wrapper otomatis (`.devcontainer`). Lalu `./scripts/build.sh` -> `dist/app-debug.apk`.

## Output di HP
Folder `Download/CameraRawDebug/`: `PRO_v0.14_<waktu>_cam<id>.png|.dng|.jpg`, `camera_debug.log`, dan file uji dari menu Debug.

## v0.13: Bracket AE (eksperimen)

Menu Pro, format simpan RAW DNG, Preview ON: tombol **BRACKET 3x** mengambil 3 frame RAW10 dengan AE compensation
berbeda (frame tengah = EV slider saat ini, lalu -1 EV, lalu +1 EV), masing-masing disimpan sebagai DNG.
Nama file: `PRO_RAW10_v0.13_<waktu>_cam<id>_br<n>of3_ev<m|p><indeks>_iso<ISO>_<ms>ms.dng`
(`m` = minus, `p` = plus; indeks dalam langkah EV kamera, sekitar 0,17 EV per langkah).
Ringkasan di log: ISO x shutter tiap frame dibanding frame tengah (terukur vs diharapkan).
Belum ada merge; ini hanya untuk membuktikan AE compensation berpengaruh di ultrawide.

## v0.14: Bracket 3 sampai 5 frame + mode Shutter

Panel Pro, bagian **Bracket**:

- **Jumlah frame** 3, 4, atau 5. Urutan: tengah, -1, +1, -2, +2 (dikali langkah EV). 4 frame = tengah, -1, +1, -2.
- **Langkah EV**: 0,5 / 1 / 1,5 / 2 EV.
- **Mode AE comp.** (seperti v0.13): AE compensation berbeda per frame. Hanya berlaku sampai +-2 EV, dan tidak berubah bila ISO/shutter AE sudah mentok.
- **Mode Shutter (ISO tetap)**: frame tengah = ISO dan shutter dari slider Pro (manual). Frame lain hanya mengubah shutter (kali/bagi 2 pangkat langkah EV), ISO tidak berubah.
  Bila AE sedang ON saat tombol ditekan, AE dimatikan dan nilai AE terakhir dipakai sebagai frame tengah.
- **Peringatan shutter** hanya pemberitahuan (tidak memblokir), bisa diatur 1/15 s .. 1 s atau dimatikan. Batas keras tetap dari HAL (rentang shutter kamera).
- Ringkasan rencana (shutter/EV tiap frame, catatan, perkiraan total waktu) tampil di panel; log akhir membandingkan eksposur diminta vs terukur dan menandai bila HAL mengubah shutter.
- Dua saklar "Merge otomatis" dan "Simpan frame asli" sudah ada tetapi belum aktif (merge di aplikasi menyusul v0.15).

Nama file RAW kini memuat mikrodetik: `..._iso<ISO>_<ms>ms_<us>us.dng`. Mode Shutter memakai tag `_br<n>of<N>_sh<m|p><persepuluh EV>`
(mis. `_br2of5_shm10` = -1,0 EV). DNG Bayer hasil app kini juga menulis Exif ExposureTime dan ISO (dibaca merge nanti).

## v0.14.1: Log di menu Pro

Tombol **LOG** di baris bawah menu Pro membuka panel log. Tombol: **Salin semua** (ke papan klip, bisa ditempel ke chat), **Simpan file** (`camera_debug.log` di `Download/CameraRawDebug/`), **Tutup**. Teks log bisa dipilih. Panel menutup otomatis saat pindah ke menu Debug.

## v0.15: Merge bracket di aplikasi (OpenCV)

- Setelah bracket 3 sampai 5 frame selesai, aplikasi bisa menggabungkannya menjadi **satu DNG linear 16-bit** (RGB, tanpa tone/gaya,
  tetap di ruang warna kamera; rentang cahaya sampai beberapa stop di atas batas jenuh frame tengah). Nama: `PRO_<versi>_<waktu>_cam<id>_MERGE_<n>f.dng`.
- Saklar di panel Bracket: **Merge otomatis** dan **Simpan frame asli** (minimal satu aktif). Tombol **Gabungkan bracket terakhir** menggabungkan
  frame bracket terakhir yang masih di memori (hilang bila aplikasi ditutup atau bracket baru dimulai).
- Alur: black level per posisi 2x2 -> demosaic EA -> alignment ECC affine terhadap frame tengah -> bobot validitas x waktu eksposur (dari
  SENSOR_EXPOSURE_TIME) -> rata-rata linear. Frame tergelap jadi cadangan di piksel yang jenuh di semua frame. Alignment memakai terjemahan
  resolusi penuh (bug skala 1/2 di skrip Python lama sudah dikoreksi di sini).
- Matriks warna: OnePlus 8 (IN2019) ultrawide memakai hasil kalibrasi layar v2; perangkat lain memakai ColorMatrix1 dari HAL.
- Wajib: OpenCV termuat (`OpenCVLoader.initLocal()`); bila gagal, merge dinonaktifkan dan frame asli selalu disimpan.
- HP tanpa RAW (jalur YUV/JPEG) belum didukung: menyusul v0.16.

## v0.16: Editor foto (slider selengkap Lightroom/GCam) + preset

Tombol **Buka editor foto** di panel Bracket membuka `DevelopActivity`. Sumber: hasil merge terakhir, DNG terakhir (satu frame buatan aplikasi),
atau berkas DNG buatan aplikasi lewat pemilih file (DNG linear 16-bit hasil merge atau DNG Bayer RAW10 tanpa kompresi).

Slider (long-press label = kembalikan ke bawaan; tanda `*` = sudah diubah):
- **Cahaya**: eksposur (relatif terhadap EV otomatis), midtone, kontras, highlight, bayangan, putih, hitam, kompresi rentang HDR, dehaze.
  Highlight/bayangan/putih/hitam bekerja di lapisan basis (domain log) menurut zona kecerahan, sehingga +-100 berarti perubahan besar (sampai +-2,5 EV).
- **Presence**: tekstur (detail halus) dan clarity (kontras tengah).
- **Warna**: suhu, tint, vibrance (melindungi kulit), saturasi, redam warna di bayangan, netralkan warna highlight.
- **HSL** per 8 pita warna (hue, saturasi, luminans) dan **Color grading** (bayangan/midtone/highlight + keseimbangan), di ruang OKLab.
- **Detail**: penajaman (jumlah, radius, detail halus, masking tepi), derau luma, derau warna (guided filter, dipandu luma), jaga tepi warna.
- **Efek**: vinyet (+kelembutan), grain. **Gaya**: kurva tone (Galeri OnePlus, Netral, Kontras, Cerah), kualitas JPEG, ukuran ekspor.

Preset: bawaan (Bawaan, Netral, Pop daun dan langit, HDR kuat, Malam bersih, Kontras tinggi, Hitam putih) + preset sendiri (**Simpan/Hapus**),
**Ekspor** ke `Download/CameraRawDebug/presets/<nama>.json` dan **Impor** dari berkas JSON. Berkas bertanda `format: CameraRawDebug-preset`;
kunci yang tidak dikenal diabaikan dan nilai dijepit ke rentangnya.

Keluaran: `EDIT_<sumber>_<waktu>.jpg` (8-bit, dither) atau `.png` (16-bit) di `Download/CameraRawDebug/`.
Preview memakai sisi terpanjang 900 px; ekspor memakai resolusi penuh (atau 75/50/25%).
Mesin diporting dari referensi Python `develop_ref.py`. DNG satu frame dari jalur DngCreator (perangkat dengan buffer RAW nominal) belum bisa dibuka di editor.
