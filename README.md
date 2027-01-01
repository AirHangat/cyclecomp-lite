# CycleComp Lite (Tanpa Google Play Services)

Proyek Android *native* (Java + XML) siap build menjadi APK lewat **GitHub Actions** maupun **Android Studio**.

## Cara Build APK di GitHub Actions
1. Buat repository baru di GitHub dengan branch `main`.
2. Ekstrak seluruh isi file ZIP ini, lalu upload/push semua file **termasuk folder `.github/`**.
   - Jika memakai upload lewat browser (`Add file -> Upload files`), pastikan folder `.github/workflows/build-apk.yml` benar-benar ikut terunggah. Jika tidak terbaca, buat file manual di GitHub lewat `Add file -> Create new file` dengan nama `.github/workflows/build-apk.yml` lalu salin isinya.
3. Buka tab **Actions** dan tunggu workflow **Build CycleComp APK** selesai (centang hijau).
4. Klik workflow tersebut -> bagian **Artifacts** -> unduh `cyclecomp-debug-apk` -> ekstrak -> instal `app-debug.apk`.

## Cara Push Cepat via PowerShell (PC Windows dengan Git)
Jalankan di dalam folder hasil ekstrak:
```powershell
git init -b main
git add .
git commit -m "Initial CycleComp project"
git remote add origin https://github.com/USERNAME/NAMA-REPO.git
git push -u origin main
```

## Catatan Peta Offline (`osmdroid`) & GPX
- **Peta Offline:** letakkan file `.sqlite` / `.mbtiles` di `/sdcard/osmdroid/` (Android <= 10) atau `Android/data/com.example.cyclecomp/files/osmdroid/` (Android 11+).
- **File GPX:** tersimpan di `Documents/CycleComp/`.
