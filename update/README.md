
# Folder update

Unggah `CameraRawDebug-v*.zip` ke folder ini lewat web GitHub (Add file > Upload files > Commit).
Workflow "Pasang Zip dan Bangun APK" (pasang.yml) akan:
1. mengekstrak zip ke repo (folder `.github/` di dalam zip dilewati),
2. commit dan menghapus zip dari folder ini,
3. membangun APK. Unduh dari tab Actions > run terbaru > Artifacts (`CameraRawDebug-v<versi>-debug-apk`).

Bila beberapa zip diunggah sekaligus, dipasang berurutan menurut nomor versi (terbaru terakhir).
