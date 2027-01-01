package com.example.cyclecomp;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import org.osmdroid.util.GeoPoint;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

public class RideTrackingService extends Service implements LocationListener {

    private static final String CHANNEL_ID = "cyclecomp_channel";
    private static final int NOTIF_ID = 101;

    // Ambang Auto-Pause (1.8 km/h = 0.5 m/s) dan Filter Ketinggian GPS (4 meter)
    private static final float AUTO_PAUSE_SPEED_MS = 0.5f;
    private static final double ELEVATION_THRESHOLD_M = 4.0;

    // Standard Bluetooth GATT UUIDs (Heart Rate & Cycling Speed/Cadence)
    private static final UUID UUID_HR_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HR_MEASUREMENT = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CSC_SERVICE = UUID.fromString("00001816-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CSC_MEASUREMENT = UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static class TrackPoint {
        public double lat, lon, ele;
        public long timestamp;
        public int hr, cadence;

        public TrackPoint(double lat, double lon, double ele, long timestamp, int hr, int cadence) {
            this.lat = lat;
            this.lon = lon;
            this.ele = ele;
            this.timestamp = timestamp;
            this.hr = hr;
            this.cadence = cadence;
        }
    }

    private final IBinder binder = new LocalBinder();
    private LocationManager locationManager;
    private final Handler timerHandler = new Handler(Looper.getMainLooper());

    // State Rekaman
    public boolean isRecording = false;
    public boolean isAutoPaused = false;
    public boolean hasGpsFix = false;
    public double currentLat = 0, currentLon = 0;

    // Metrik Perjalanan
    public float currentSpeedKmh = 0f;
    public float maxSpeedKmh = 0f;
    public double totalDistanceMeters = 0.0;
    public long movingTimeSec = 0;
    public double currentElevation = 0.0;
    public double totalAscentMeters = 0.0;

    private Location lastValidLocation = null;
    private Double anchorElevation = null;
    private long lastMovementTimestamp = 0;
    public final List<TrackPoint> trackPoints = new ArrayList<>();
    public final List<GeoPoint> routeGeoPoints = new ArrayList<>();

    // Sensor BLE
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private final List<BluetoothGatt> connectedGatts = new ArrayList<>();
    public String bleStatusText = "BLE: Terputus";
    public int currentHeartRate = 0;
    public int currentCadence = 0;
    private int lastCrankRevs = -1;
    private int lastCrankEventTime = -1;

    public class LocalBinder extends Binder {
        public RideTrackingService getService() {
            return RideTrackingService.this;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) {
            bluetoothAdapter = bm.getAdapter();
        }
    }

    @SuppressLint("MissingPermission")
    public void startGpsUpdates() {
        try {
            if (locationManager != null) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1.0f, this);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void startRide() {
        if (!isRecording) {
            isRecording = true;
            isAutoPaused = false;
            lastMovementTimestamp = System.currentTimeMillis();
            startForeground(NOTIF_ID, buildNotification("Merekam aktivitas gowes..."));
            timerHandler.removeCallbacks(timerRunnable);
            timerHandler.postDelayed(timerRunnable, 1000);
        }
    }

    public void pauseRide() {
        isRecording = false;
        isAutoPaused = false;
        currentSpeedKmh = 0f;
        timerHandler.removeCallbacks(timerRunnable);
        updateNotification("Dijeda (Manual)");
    }

    public void resetRide() {
        isRecording = false;
        isAutoPaused = false;
        timerHandler.removeCallbacks(timerRunnable);
        currentSpeedKmh = 0f;
        maxSpeedKmh = 0f;
        totalDistanceMeters = 0.0;
        movingTimeSec = 0;
        totalAscentMeters = 0.0;
        lastValidLocation = null;
        anchorElevation = null;
        trackPoints.clear();
        routeGeoPoints.clear();
        stopForeground(true);
    }

    private final Runnable timerRunnable = new Runnable() {
        @Override
        public void run() {
            if (isRecording) {
                long now = System.currentTimeMillis();
                // Auto-pause jika tidak ada pergerakan > 3.5 detik
                if (now - lastMovementTimestamp > 3500) {
                    isAutoPaused = true;
                    currentSpeedKmh = 0f;
                }
                if (!isAutoPaused) {
                    movingTimeSec++;
                }
                if (movingTimeSec % 5 == 0) {
                    String status = isAutoPaused ? "Auto-Pause" :
                            String.format(Locale.US, "%.1f km/h | %.2f km", currentSpeedKmh, totalDistanceMeters / 1000.0);
                    updateNotification(status);
                }
                timerHandler.postDelayed(this, 1000);
            }
        }
    };

    @Override
    public void onLocationChanged(@NonNull Location location) {
        if (location.hasAccuracy() && location.getAccuracy() > 25.0f) {
            return; // Abaikan sinyal GPS yang terlalu meleset
        }

        hasGpsFix = true;
        currentLat = location.getLatitude();
        currentLon = location.getLongitude();

        if (location.hasAltitude()) {
            currentElevation = location.getAltitude();
        }

        if (!isRecording) return;

        float speedMs = location.hasSpeed() ? location.getSpeed() : 0f;
        if (lastValidLocation != null && !location.hasSpeed()) {
            float dt = (location.getTime() - lastValidLocation.getTime()) / 1000f;
            if (dt > 0) speedMs = lastValidLocation.distanceTo(location) / dt;
        }

        if (speedMs >= AUTO_PAUSE_SPEED_MS) {
            isAutoPaused = false;
            lastMovementTimestamp = System.currentTimeMillis();
            currentSpeedKmh = speedMs * 3.6f;

            if (currentSpeedKmh > maxSpeedKmh && currentSpeedKmh < 120f) {
                maxSpeedKmh = currentSpeedKmh;
            }

            if (lastValidLocation != null) {
                float dist = lastValidLocation.distanceTo(location);
                if (dist > 0.5f && dist < 100f) {
                    totalDistanceMeters += dist;
                }
            }

            // Filter Hysteresis Ketinggian GPS
            if (location.hasAltitude()) {
                if (anchorElevation == null) {
                    anchorElevation = currentElevation;
                } else {
                    double diff = currentElevation - anchorElevation;
                    if (diff >= ELEVATION_THRESHOLD_M) {
                        totalAscentMeters += diff;
                        anchorElevation = currentElevation;
                    } else if (diff <= -ELEVATION_THRESHOLD_M) {
                        anchorElevation = currentElevation;
                    }
                }
            }

            lastValidLocation = location;
            trackPoints.add(new TrackPoint(currentLat, currentLon, currentElevation,
                    System.currentTimeMillis(), currentHeartRate, currentCadence));
            routeGeoPoints.add(new GeoPoint(currentLat, currentLon));
        } else {
            currentSpeedKmh = 0f;
        }
    }

    public float getAverageSpeedKmh() {
        if (movingTimeSec <= 0) return 0f;
        return (float) ((totalDistanceMeters / 1000.0) / (movingTimeSec / 3600.0));
    }

    // --- PEMINDAIAN & KONEKSI SENSOR BLE (HR & CADENCE) ---
    @SuppressLint("MissingPermission")
    public void startBleScan() {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            bleStatusText = "BLE: Bluetooth mati";
            return;
        }
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) return;

        bleStatusText = "BLE: Memindai...";
        bleScanner.startScan(scanCallback);
        timerHandler.postDelayed(() -> {
            try {
                if (bleScanner != null) bleScanner.stopScan(scanCallback);
                if (connectedGatts.isEmpty()) bleStatusText = "BLE: Tidak ditemukan";
            } catch (Exception ignored) {}
        }, 10000);
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            if (device == null || result.getScanRecord() == null) return;

            List<android.os.ParcelUuid> uuids = result.getScanRecord().getServiceUuids();
            if (uuids != null) {
                for (android.os.ParcelUuid pUuid : uuids) {
                    UUID u = pUuid.getUuid();
                    if (u.equals(UUID_HR_SERVICE) || u.equals(UUID_CSC_SERVICE)) {
                        bleStatusText = "BLE: Menghubungkan...";
                        device.connectGatt(RideTrackingService.this, false, gattCallback);
                        break;
                    }
                }
            }
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedGatts.add(gatt);
                bleStatusText = "BLE: Terhubung (" + connectedGatts.size() + ")";
                gatt.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedGatts.remove(gatt);
                bleStatusText = connectedGatts.isEmpty() ? "BLE: Terputus" : "BLE: Terhubung (" + connectedGatts.size() + ")";
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            subscribeCharacteristic(gatt, UUID_HR_SERVICE, UUID_HR_MEASUREMENT);
            subscribeCharacteristic(gatt, UUID_CSC_SERVICE, UUID_CSC_MEASUREMENT);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            byte[] data = characteristic.getValue();
            if (data == null || data.length == 0) return;

            if (UUID_HR_MEASUREMENT.equals(characteristic.getUuid())) {
                int flag = data[0] & 0xFF;
                if ((flag & 0x01) == 0 && data.length >= 2) {
                    currentHeartRate = data[1] & 0xFF;
                } else if (data.length >= 3) {
                    currentHeartRate = ((data[2] & 0xFF) << 8) | (data[1] & 0xFF);
                }
            } else if (UUID_CSC_MEASUREMENT.equals(characteristic.getUuid())) {
                int flags = data[0] & 0xFF;
                boolean hasWheel = (flags & 0x01) != 0;
                boolean hasCrank = (flags & 0x02) != 0;
                int offset = 1 + (hasWheel ? 6 : 0);

                if (hasCrank && data.length >= offset + 4) {
                    int crankRevs = ((data[offset + 1] & 0xFF) << 8) | (data[offset] & 0xFF);
                    int crankTime = ((data[offset + 3] & 0xFF) << 8) | (data[offset + 2] & 0xFF);

                    if (lastCrankRevs >= 0) {
                        int revDiff = (crankRevs - lastCrankRevs) & 0xFFFF;
                        int timeDiff = (crankTime - lastCrankEventTime) & 0xFFFF;
                        if (revDiff > 0 && timeDiff > 0) {
                            double seconds = timeDiff / 1024.0;
                            currentCadence = (int) Math.round((revDiff / seconds) * 60.0);
                        } else if (timeDiff == 0) {
                            currentCadence = 0;
                        }
                    }
                    lastCrankRevs = crankRevs;
                    lastCrankEventTime = crankTime;
                }
            }
        }
    };

    @SuppressLint("MissingPermission")
    private void subscribeCharacteristic(BluetoothGatt gatt, UUID serviceUuid, UUID charUuid) {
        BluetoothGattService service = gatt.getService(serviceUuid);
        if (service == null) return;
        BluetoothGattCharacteristic ch = service.getCharacteristic(charUuid);
        if (ch == null) return;
        gatt.setCharacteristicNotification(ch, true);
        BluetoothGattDescriptor desc = ch.getDescriptor(UUID_CCCD);
        if (desc != null) {
            desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            gatt.writeDescriptor(desc);
        }
    }

    // --- EKSPOR GPX 1.1 ---
    public String exportToGpx() {
        if (trackPoints.isEmpty()) return null;

        SimpleDateFormat fileFmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        String fileName = "Ride_" + fileFmt.format(new Date()) + ".gpx";

        SimpleDateFormat isoFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        isoFmt.setTimeZone(TimeZone.getTimeZone("UTC"));

        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<gpx version=\"1.1\" creator=\"CycleCompLite\" xmlns=\"http://www.topografix.com/GPX/1/1\" xmlns:gpxtpx=\"http://www.garmin.com/xmlschemas/TrackPointExtension/v1\">\n");
        sb.append("  <trk><name>").append(fileName).append("</name><trkseg>\n");

        for (TrackPoint pt : trackPoints) {
            sb.append(String.format(Locale.US, "    <trkpt lat=\"%.7f\" lon=\"%.7f\">\n", pt.lat, pt.lon));
            sb.append(String.format(Locale.US, "      <ele>%.1f</ele>\n", pt.ele));
            sb.append("      <time>").append(isoFmt.format(new Date(pt.timestamp))).append("</time>\n");
            if (pt.hr > 0 || pt.cadence > 0) {
                sb.append("      <extensions><gpxtpx:TrackPointExtension>\n");
                if (pt.hr > 0) sb.append("        <gpxtpx:hr>").append(pt.hr).append("</gpxtpx:hr>\n");
                if (pt.cadence > 0) sb.append("        <gpxtpx:cad>").append(pt.cadence).append("</gpxtpx:cad>\n");
                sb.append("      </gpxtpx:TrackPointExtension></extensions>\n");
            }
            sb.append("    </trkpt>\n");
        }
        sb.append("  </trkseg></trk>\n</gpx>\n");

        try {
            byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/CycleComp");
                Uri uri = getContentResolver().insert(MediaStore.Files.getContentUri("external"), values);
                if (uri != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        if (os != null) os.write(bytes);
                    }
                    return "Documents/CycleComp/" + fileName;
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "CycleComp");
                if (!dir.exists()) dir.mkdirs();
                File file = new File(dir, fileName);
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(bytes);
                }
                return file.getAbsolutePath();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "CycleComp GPS", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("CycleComp Aktif")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override
    public void onProviderEnabled(@NonNull String provider) {}
    @Override
    public void onProviderDisabled(@NonNull String provider) {}

    @SuppressLint("MissingPermission")
    @Override
    public void onDestroy() {
        super.onDestroy();
        timerHandler.removeCallbacks(timerRunnable);
        if (locationManager != null) locationManager.removeUpdates(this);
        for (BluetoothGatt gatt : connectedGatts) {
            gatt.disconnect();
            gatt.close();
        }
    }
}
