package com.example.cyclecomp;

import org.osmdroid.tileprovider.tilesource.XYTileSource;
import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.osmdroid.config.Configuration;
import org.osmdroid.tileprovider.tilesource.TileSourceFactory;
import org.osmdroid.util.GeoPoint;
import org.osmdroid.views.MapView;
import org.osmdroid.views.overlay.Marker;
import org.osmdroid.views.overlay.Polyline;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMISSIONS = 1001;

    private RideTrackingService trackingService;
    private boolean isBound = false;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private TextView tvGpsStatus, tvBleStatus, tvStatusBadge;
    private TextView tvSpeed, tvDistance, tvMovingTime, tvAvgSpeed, tvMaxSpeed;
    private TextView tvElevation, tvAscent, tvHeartRate, tvCadence;
    private Button btnStartPause, btnStopExport, btnBleScan;

    private MapView mapView;
    private Marker currentPosMarker;
    private Polyline routePolyline;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            RideTrackingService.LocalBinder binder = (RideTrackingService.LocalBinder) service;
            trackingService = binder.getService();
            isBound = true;
            if (hasRequiredPermissions()) {
                trackingService.startGpsUpdates();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            isBound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Konfigurasi osmdroid (wajib sebelum setContentView)
        Context ctx = getApplicationContext();
        Configuration.getInstance().load(ctx, PreferenceManager.getDefaultSharedPreferences(ctx));
        // Jangan gunakan getPackageName() karena masih memakai prefix com.example.*
        Configuration.getInstance().setUserAgentValue(
        "CycleCompLite/1.0 (https://github.com/AirHangat/cyclecomp-lite)"
        );

        setContentView(R.layout.activity_main);
        initViews();
        setupMap();
        checkAndRequestPermissions();

        Intent intent = new Intent(this, RideTrackingService.class);
        startService(intent);
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE);

        uiHandler.post(uiUpdateRunnable);
    }

    private void initViews() {
        tvGpsStatus = findViewById(R.id.tvGpsStatus);
        tvBleStatus = findViewById(R.id.tvBleStatus);
        tvStatusBadge = findViewById(R.id.tvStatusBadge);
        tvSpeed = findViewById(R.id.tvSpeed);
        tvDistance = findViewById(R.id.tvDistance);
        tvMovingTime = findViewById(R.id.tvMovingTime);
        tvAvgSpeed = findViewById(R.id.tvAvgSpeed);
        tvMaxSpeed = findViewById(R.id.tvMaxSpeed);
        tvElevation = findViewById(R.id.tvElevation);
        tvAscent = findViewById(R.id.tvAscent);
        tvHeartRate = findViewById(R.id.tvHeartRate);
        tvCadence = findViewById(R.id.tvCadence);

        btnStartPause = findViewById(R.id.btnStartPause);
        btnStopExport = findViewById(R.id.btnStopExport);
        btnBleScan = findViewById(R.id.btnBleScan);

        btnStartPause.setOnClickListener(v -> {
            if (!isBound) return;
            if (!hasRequiredPermissions()) {
                Toast.makeText(this, "Izinkan akses Lokasi Presisi terlebih dahulu", Toast.LENGTH_SHORT).show();
                checkAndRequestPermissions();
                return;
            }
            if (!trackingService.isRecording) {
                trackingService.startRide();
                btnStartPause.setText("JEDA");
                btnStartPause.setBackgroundColor(Color.parseColor("#EF6C00"));
            } else {
                trackingService.pauseRide();
                btnStartPause.setText("LANJUT");
                btnStartPause.setBackgroundColor(Color.parseColor("#2E7D32"));
            }
        });

        btnStopExport.setOnClickListener(v -> {
            if (!isBound) return;
            new AlertDialog.Builder(this)
                    .setTitle("Simpan & Selesai?")
                    .setMessage("Rekaman akan diekspor ke file GPX dan penghitung di-reset.")
                    .setPositiveButton("Simpan GPX", (dialog, which) -> {
                        String path = trackingService.exportToGpx();
                        if (path != null) {
                            Toast.makeText(this, "Tersimpan di: " + path, Toast.LENGTH_LONG).show();
                        } else {
                            Toast.makeText(this, "Belum ada data rute untuk disimpan", Toast.LENGTH_SHORT).show();
                        }
                        trackingService.resetRide();
                        routePolyline.setPoints(new ArrayList<>());
                        btnStartPause.setText("MULAI");
                        btnStartPause.setBackgroundColor(Color.parseColor("#2E7D32"));
                    })
                    .setNegativeButton("Batal", null)
                    .show();
        });

        btnBleScan.setOnClickListener(v -> {
            if (isBound) {
                trackingService.startBleScan();
                Toast.makeText(this, "Memindai sensor HR / Cadence...", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void setupMap() {
        mapView = findViewById(R.id.mapView);
        mapView.setTileSource(new XYTileSource(
                "CartoVoyager",
                0,
                19,
                256,
                ".png",
                new String[]{
                        "https://a.basemaps.cartocdn.com/rastertiles/voyager/",
                        "https://b.basemaps.cartocdn.com/rastertiles/voyager/",
                        "https://c.basemaps.cartocdn.com/rastertiles/voyager/"
                },
                "© OpenStreetMap contributors, © CARTO"
        ));
        mapView.setMultiTouchControls(true);
        mapView.getController().setZoom(16.0);

        routePolyline = new Polyline();
        routePolyline.getOutlinePaint().setColor(Color.parseColor("#1565C0"));
        routePolyline.getOutlinePaint().setStrokeWidth(8f);
        mapView.getOverlays().add(routePolyline);

        currentPosMarker = new Marker(mapView);
        currentPosMarker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER);
        mapView.getOverlays().add(currentPosMarker);
    }

    private final Runnable uiUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            if (isBound && trackingService != null) {
                if (trackingService.hasGpsFix) {
                    tvGpsStatus.setText("GPS: Terkunci");
                    tvGpsStatus.setTextColor(Color.parseColor("#2E7D32"));

                    GeoPoint pos = new GeoPoint(trackingService.currentLat, trackingService.currentLon);
                    currentPosMarker.setPosition(pos);
                    mapView.getController().setCenter(pos);
                    routePolyline.setPoints(trackingService.routeGeoPoints);
                    mapView.invalidate();
                } else {
                    tvGpsStatus.setText("GPS: Mencari satelit...");
                    tvGpsStatus.setTextColor(Color.parseColor("#D32F2F"));
                }

                tvBleStatus.setText(trackingService.bleStatusText);

                if (!trackingService.isRecording) {
                    tvStatusBadge.setText("SIAP / JEDA (km/h)");
                    tvStatusBadge.setTextColor(Color.parseColor("#37474F"));
                } else if (trackingService.isAutoPaused) {
                    tvStatusBadge.setText("AUTO-PAUSE (km/h)");
                    tvStatusBadge.setTextColor(Color.parseColor("#EF6C00"));
                } else {
                    tvStatusBadge.setText("MEREKAM (km/h)");
                    tvStatusBadge.setTextColor(Color.parseColor("#2E7D32"));
                }

                tvSpeed.setText(String.format(Locale.US, "%.1f", trackingService.currentSpeedKmh));
                tvDistance.setText(String.format(Locale.US, "%.2f", trackingService.totalDistanceMeters / 1000.0));
                tvMovingTime.setText(formatDuration(trackingService.movingTimeSec));
                tvAvgSpeed.setText(String.format(Locale.US, "%.1f", trackingService.getAverageSpeedKmh()));
                tvMaxSpeed.setText(String.format(Locale.US, "%.1f", trackingService.maxSpeedKmh));
                tvElevation.setText(String.format(Locale.US, "%.0f", trackingService.currentElevation));
                tvAscent.setText(String.format(Locale.US, "%.0f", trackingService.totalAscentMeters));

                tvHeartRate.setText(trackingService.currentHeartRate > 0
                        ? String.valueOf(trackingService.currentHeartRate) : "--");
                tvCadence.setText(trackingService.currentCadence > 0
                        ? String.valueOf(trackingService.currentCadence) : "--");
            }
            uiHandler.postDelayed(this, 1000);
        }
    };

    private String formatDuration(long totalSec) {
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
    }

    private boolean hasRequiredPermissions() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void checkAndRequestPermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN);
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        ActivityCompat.requestPermissions(this, perms.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS && hasRequiredPermissions() && isBound) {
            trackingService.startGpsUpdates();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mapView != null) mapView.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mapView != null) mapView.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        uiHandler.removeCallbacks(uiUpdateRunnable);
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
    }
}
