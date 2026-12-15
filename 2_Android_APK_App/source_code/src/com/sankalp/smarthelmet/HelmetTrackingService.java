package com.sankalp.smarthelmet;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.os.ParcelUuid;
import java.util.UUID;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.telephony.SmsManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.List;
import java.util.Locale;

public class HelmetTrackingService extends Service implements LocationListener, SensorEventListener, Runnable {

    private static final String TAG = "HelmetTrackingService";
    private static final String CHANNEL_ID = "SmartHelmetGuardianChannel";
    private static final int NOTIFICATION_ID = 1001;

    private LocationManager locationManager;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothGatt bluetoothGatt;
    private HelmetBleScanCallback scanCallback;
    private HelmetBleGattCallback gattCallback;

    private Handler simulationHandler;
    private RideSimulatorEngine simulatorEngine;
    private CallEscalationManager callEscalationManager;
    private boolean isSimulationActive = false;
    private boolean hasRealGpsFix = false;
    private float currentAccuracy = 999.0f;

    // BT state receiver — restarts BLE scan automatically when user turns BT back ON
    private BroadcastReceiver bluetoothStateReceiver;
    private boolean isBleScanningOrConnected = false;

    private SensorManager sensorManager;
    private Sensor accelSensor;
    private long lastAccelTimestampNs = 0;
    private double lastGpsSpeedKmph = 0.0;
    private float[] gravity = new float[3];

    private double currentLat = 18.45290;
    private double currentLng = 73.85530;
    private double currentSpeed = 0.0;
    private double currentHeading = 0.0;
    private double currentGForce = 1.02;
    private boolean isHelmetWorn = false;
    private int currentAlcohol = 0;
    private boolean isBleConnected = false;
    private int helmetBatteryPct = -1;       // -1 = No fuel gauge attached, 0..100 = Real %
    private int lastKnownBatteryPct = -1;
    private boolean isEmergencyBypassActive = false;
    private long emergencyBypassExpiresAt = 0;
    private boolean emergencyBypassUsed = false;

    private static final UUID BIKE_SERVICE_UUID = UUID.fromString("5fafc201-1fb5-459e-8fcc-c5c9c331914b");
    private static final UUID BIKE_CHAR_UUID    = UUID.fromString("ceb5483e-36e1-4688-b7f5-ea07361b26a8");
    private BluetoothGatt bikeBypassGatt;
    private BikeBypassScanCallback bikeBypassScanCallback;
    private boolean isBikeBypassScanning = false;

    private static class BikeBypassScanCallback extends ScanCallback {
        private final java.lang.ref.WeakReference<HelmetTrackingService> serviceRef;
        private final boolean enable;
        BikeBypassScanCallback(HelmetTrackingService svc, boolean enable) {
            this.serviceRef = new java.lang.ref.WeakReference<>(svc);
            this.enable = enable;
        }
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            HelmetTrackingService svc = serviceRef.get();
            if (svc == null || result == null || result.getDevice() == null) return;
            BluetoothDevice dev = result.getDevice();
            ScanRecord rec = result.getScanRecord();
            String name = null;
            try { name = dev.getName(); } catch (SecurityException ignored) {}
            if (name == null && rec != null) name = rec.getDeviceName();

            boolean matchName = (name != null && name.toLowerCase().contains("guardian_bike"));
            boolean matchUuid = false;
            if (rec != null && rec.getServiceUuids() != null) {
                for (ParcelUuid pu : rec.getServiceUuids()) {
                    if (pu != null && BIKE_SERVICE_UUID.equals(pu.getUuid())) {
                        matchUuid = true;
                        break;
                    }
                }
            }
            if (!matchName && !matchUuid) return;
            svc.onBikeBypassDeviceFound(dev, this, enable);
        }
        @Override
        public void onScanFailed(int errorCode) {
            HelmetTrackingService svc = serviceRef.get();
            if (svc != null) {
                svc.isBikeBypassScanning = false;
                svc.broadcastBypassStatus("Bike scan failed (code " + errorCode + ")");
            }
        }
    }

    private static class BikeBypassGattCallback extends BluetoothGattCallback {
        private final java.lang.ref.WeakReference<HelmetTrackingService> serviceRef;
        private final boolean enable;
        BikeBypassGattCallback(HelmetTrackingService svc, boolean enable) {
            this.serviceRef = new java.lang.ref.WeakReference<>(svc);
            this.enable = enable;
        }
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            HelmetTrackingService svc = serviceRef.get();
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                try { gatt.discoverServices(); } catch (SecurityException ignored) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                try { gatt.close(); } catch (Exception ignored) {}
                if (svc != null && svc.bikeBypassGatt == gatt) svc.bikeBypassGatt = null;
            }
        }
        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            HelmetTrackingService svc = serviceRef.get();
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (svc != null) svc.broadcastBypassStatus("Bike BLE service discovery failed.");
                try { gatt.disconnect(); } catch (Exception ignored) {}
                return;
            }
            BluetoothGattService bsvc = gatt.getService(BIKE_SERVICE_UUID);
            BluetoothGattCharacteristic ch = (bsvc != null) ? bsvc.getCharacteristic(BIKE_CHAR_UUID) : null;
            if (ch == null) {
                if (svc != null) svc.broadcastBypassStatus("Bike bypass characteristic not found.");
                try { gatt.disconnect(); } catch (Exception ignored) {}
                return;
            }
            String cmd = enable ? "BYPASS_ON:GUARDIAN_LOW_BATT" : "BYPASS_OFF";
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    gatt.writeCharacteristic(ch, cmd.getBytes(), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                } else {
                    ch.setValue(cmd.getBytes());
                    gatt.writeCharacteristic(ch);
                }
            } catch (SecurityException ignored) {}
        }
        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            HelmetTrackingService svc = serviceRef.get();
            if (svc != null) {
                svc.onBikeBypassWriteComplete(status == BluetoothGatt.GATT_SUCCESS, enable, status);
            }
            try { gatt.disconnect(); } catch (Exception ignored) {}
        }
    }

    public void setBleConnected(boolean connected) {
        this.isBleConnected = connected;
        if (!connected) {
            this.isHelmetWorn = false;
            this.currentAlcohol = 0;
            this.currentGForce = 1.0;
        }
        broadcastBypassStatus(connected ? "Helmet connected" : "Helmet offline / disconnected");
    }

    public boolean isBypassEligible() {
        if (isBleConnected) {
            // Eligible ONLY if fuel gauge reports <= 15%
            return (helmetBatteryPct >= 0 && helmetBatteryPct <= 15);
        } else {
            // Helmet completely dead/offline: eligible if no fuel gauge (-1) or last known <= 15%
            return (lastKnownBatteryPct == -1 || lastKnownBatteryPct <= 15);
        }
    }

    public void broadcastBypassStatus(String note) {
        if (isEmergencyBypassActive && System.currentTimeMillis() > emergencyBypassExpiresAt) {
            isEmergencyBypassActive = false;
        }
        Intent intent = new Intent("HELMET_BYPASS_STATUS");
        intent.setPackage(getPackageName());
        intent.putExtra("BATTERY_PCT", helmetBatteryPct);
        intent.putExtra("LAST_BATTERY_PCT", lastKnownBatteryPct);
        intent.putExtra("HELMET_CONNECTED", isBleConnected);
        intent.putExtra("ELIGIBLE", isBypassEligible());
        intent.putExtra("BYPASS_ACTIVE", isEmergencyBypassActive);
        intent.putExtra("EXPIRES_AT", emergencyBypassExpiresAt);
        intent.putExtra("NOTE", note != null ? note : "");
        sendBroadcast(intent);
    }

    public boolean isBleConnected() {
        return isBleConnected;
    }

    private String serverUrl = "https://sanrakshan-eight.vercel.app";
    private float sensitivityThresholdG = 8.0f;
    private boolean isCrashTriggered = false;
    private long lastCrashSosTimestamp = 0;
    private long lastTelemetryPostTime = 0;
    private PowerManager.WakeLock partialWakeLock;

    private Handler heartbeatHandler;
    private HeartbeatTask heartbeatRunnable;

    private static class HeartbeatTask implements Runnable {
        private final java.lang.ref.WeakReference<HelmetTrackingService> serviceRef;
        public HeartbeatTask(HelmetTrackingService service) {
            this.serviceRef = new java.lang.ref.WeakReference<>(service);
        }
        @Override
        public void run() {
            HelmetTrackingService svc = serviceRef.get();
            if (svc != null) {
                try {
                    svc.dispatchTelemetryToServer(svc.isCrashTriggered);
                } catch (Exception ignored) {}
                if (svc.heartbeatHandler != null && svc.heartbeatRunnable != null) {
                    svc.heartbeatHandler.postDelayed(this, 1800);
                }
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        SharedPreferences prefs = getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE);
        serverUrl = prefs.getString("SERVER_URL", "https://sanrakshan-eight.vercel.app");
        sensitivityThresholdG = prefs.getFloat("SENSITIVITY_G", 8.0f);
        lastKnownBatteryPct = prefs.getInt("LAST_HELMET_BATT_PCT", -1);

        // Acquire partial wake lock to keep background CPU running and prevent BLE freeze when phone is locked
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                partialWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Guardian:TrackingWakeLock");
                partialWakeLock.acquire();
                Log.i(TAG, "🔒 Partial WakeLock acquired — CPU active when screen locked");
            }
        } catch (Exception e) {
            Log.e(TAG, "WakeLock init error: " + e.getMessage());
        }

        // Load persisted real coordinates if available
        try {
            if (prefs.contains("LAST_LAT") && prefs.contains("LAST_LNG")) {
                currentLat = Double.parseDouble(prefs.getString("LAST_LAT", "18.45290"));
                currentLng = Double.parseDouble(prefs.getString("LAST_LNG", "73.85530"));
                hasRealGpsFix = prefs.getBoolean("HAS_REAL_FIX", false);
            }
        } catch (Exception ignored) {}

        scanCallback = new HelmetBleScanCallback(this);
        gattCallback = new HelmetBleGattCallback(this);
        simulatorEngine = new RideSimulatorEngine();
        callEscalationManager = new CallEscalationManager(this);
        simulationHandler = new Handler(Looper.getMainLooper());

        createNotificationChannel();
        Notification notif = buildForegroundNotification("Guardian is active — Your Silent Co-Rider for Life & Safety.");
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int serviceType = 0;
                boolean hasLocation = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                                      checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                boolean hasBle = (Build.VERSION.SDK_INT < 31) ||
                                 (checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED);

                if (hasLocation) serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
                if (hasBle) serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;

                if (serviceType != 0) {
                    startForeground(NOTIFICATION_ID, notif, serviceType);
                } else {
                    startForeground(NOTIFICATION_ID, notif);
                }
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notif);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Safe startForeground fallback: " + t.getMessage());
            try {
                startForeground(NOTIFICATION_ID, notif);
            } catch (Throwable ignored) {}
        }

        initLocationManager();
        initBluetoothLE();
        initSensors();
        registerBluetoothStateReceiver();

        heartbeatHandler = new Handler(Looper.getMainLooper());
        heartbeatRunnable = new HeartbeatTask(this);
        heartbeatHandler.postDelayed(heartbeatRunnable, 1000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String server = intent.getStringExtra("SERVER_URL");
            float sens = intent.getFloatExtra("SENSITIVITY_G", 4.0f);
            boolean simToggle = intent.getBooleanExtra("TOGGLE_SIMULATION", false);
            boolean simCrash = intent.getBooleanExtra("TRIGGER_SIM_CRASH", false);
            boolean manualSos = intent.getBooleanExtra("TRIGGER_SOS", false);

            if (server != null && !server.isEmpty()) serverUrl = server;
            sensitivityThresholdG = sens;

            if (simToggle) {
                isSimulationActive = intent.getBooleanExtra("SIM_STATE", false);
                if (isSimulationActive) {
                    isCrashTriggered = false;
                    simulatorEngine.reset();
                    simulationHandler.post(this);
                } else {
                    simulationHandler.removeCallbacks(this);
                }
            }

            if (simCrash) {
                simulatorEngine.triggerCrash(5.2);
                currentGForce = 5.2;
                handleCrashImpact(5.2);
            }

            if (manualSos) {
                triggerEmergencySosSequence("MANUAL_SOS_BUTTON", 1.0);
            }

            if ("NOTIFY_CALL_CUT_FAST".equals(intent.getAction())) {
                if (callEscalationManager != null) {
                    callEscalationManager.notifyCallEndedFast();
                }
            }

            if ("REFRESH_REAL_GPS".equals(intent.getAction())) {
                refreshRealLocation();
            }

            if (intent.hasExtra("SET_ALCOHOL_ADC")) {
                currentAlcohol = intent.getIntExtra("SET_ALCOHOL_ADC", 380);
                boolean isLocked = currentAlcohol >= 2000;
                Log.i(TAG, "🍺 Breath alcohol updated to " + currentAlcohol + " ADC (Ignition " + (isLocked ? "LOCKED" : "UNLOCKED") + ")");
                dispatchTelemetryToServer(false);
            }

            if ("TRIGGER_EMERGENCY_BYPASS".equals(intent.getAction())) {
                triggerEmergencyBikeBypass(true);
            } else if ("CANCEL_EMERGENCY_BYPASS".equals(intent.getAction())) {
                triggerEmergencyBikeBypass(false);
            } else if ("QUERY_BYPASS_STATUS".equals(intent.getAction())) {
                broadcastBypassStatus("Status synced");
            }
        }
        return START_STICKY;
    }

    @Override
    public void run() {
        if (!isSimulationActive) return;

        simulatorEngine.step();
        currentLat = simulatorEngine.getLatitude();
        currentLng = simulatorEngine.getLongitude();
        currentSpeed = simulatorEngine.getSpeed();
        currentHeading = simulatorEngine.getHeading();
        currentGForce = simulatorEngine.getGForce();

        Intent intent = new Intent("HELMET_LOCATION_UPDATE");
        intent.setPackage(getPackageName());
        intent.putExtra("LAT", currentLat);
        intent.putExtra("LNG", currentLng);
        intent.putExtra("SPEED", currentSpeed);
        intent.putExtra("HEADING", currentHeading);
        intent.putExtra("G_FORCE", currentGForce);
        intent.putExtra("IS_SIMULATION", true);
        sendBroadcast(intent);

        dispatchTelemetryToServer(false);
        simulationHandler.postDelayed(this, 1000);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Smart Helmet Guardian Active",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Continuous GPS tracking, BLE telemetry, and accident SOS monitoring.");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildForegroundNotification(String text) {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        return builder
            .setContentTitle("🛡️ Guardian Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build();
    }

    private void initLocationManager() {
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager != null) {
                if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0.5f, this);
                }
                if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1500L, 1.0f, this);
                }
                try {
                    if (LocationManager.PASSIVE_PROVIDER != null && locationManager.isProviderEnabled(LocationManager.PASSIVE_PROVIDER)) {
                        locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 1000L, 0.5f, this);
                    }
                } catch (Exception ignored) {}
                refreshRealLocation();
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Location permission: " + e.getMessage());
        }
    }

    private void refreshRealLocation() {
        if (locationManager == null) return;
        try {
            Location lastGps = null;
            Location lastNet = null;
            Location lastPassive = null;
            try { lastGps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (Exception ignored) {}
            try { lastNet = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) {}
            try { lastPassive = locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER); } catch (Exception ignored) {}

            Location best = null;
            if (lastGps != null) best = lastGps;
            else if (lastNet != null) best = lastNet;
            else if (lastPassive != null) best = lastPassive;

            if (best != null) {
                onLocationChanged(best);
            }
        } catch (SecurityException ignored) {}
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null) return;
        hasRealGpsFix = true;
        currentAccuracy = location.hasAccuracy() ? location.getAccuracy() : 4.5f;

        // If demo simulation is active, keep background real GPS synced in storage but don't overwrite simulation HUD
        if (isSimulationActive) {
            getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE).edit()
                .putString("LAST_REAL_LAT", String.format(Locale.US, "%.5f", location.getLatitude()))
                .putString("LAST_REAL_LNG", String.format(Locale.US, "%.5f", location.getLongitude()))
                .putFloat("LAST_REAL_ACCURACY", currentAccuracy)
                .putBoolean("HAS_REAL_FIX", true)
                .commit();
            return;
        }

        // Live Real GPS Mode (Default)
        currentLat = location.getLatitude();
        currentLng = location.getLongitude();
        lastGpsSpeedKmph = location.hasSpeed() ? (location.getSpeed() * 3.6) : 0.0;
        currentSpeed = (lastGpsSpeedKmph <= 0.6) ? 0.0 : lastGpsSpeedKmph;
        currentHeading = location.hasBearing() ? location.getBearing() : currentHeading;

        // Persist real last known coordinates immediately
        getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE).edit()
            .putString("LAST_LAT", String.format(Locale.US, "%.5f", currentLat))
            .putString("LAST_LNG", String.format(Locale.US, "%.5f", currentLng))
            .putString("LAST_REAL_LAT", String.format(Locale.US, "%.5f", currentLat))
            .putString("LAST_REAL_LNG", String.format(Locale.US, "%.5f", currentLng))
            .putFloat("LAST_REAL_ACCURACY", currentAccuracy)
            .putBoolean("HAS_REAL_FIX", true)
            .putLong("LAST_TIMESTAMP", System.currentTimeMillis())
            .commit();

        Intent intent = new Intent("HELMET_LOCATION_UPDATE");
        intent.setPackage(getPackageName());
        intent.putExtra("LAT", currentLat);
        intent.putExtra("LNG", currentLng);
        intent.putExtra("SPEED", currentSpeed);
        intent.putExtra("HEADING", currentHeading);
        intent.putExtra("ACCURACY", currentAccuracy);
        intent.putExtra("G_FORCE", currentGForce);
        intent.putExtra("IS_SIMULATION", false);
        intent.putExtra("HAS_REAL_FIX", true);
        intent.putExtra("PROVIDER", location.getProvider() != null ? location.getProvider() : "HARDWARE_GPS");
        sendBroadcast(intent);

        // Only push to server when BLE helmet is connected (sensors are live) OR during an active SOS
        if (isBleConnected || isCrashTriggered) {
            dispatchTelemetryToServer(isCrashTriggered);
        }
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override
    public void onProviderEnabled(String provider) {}
    @Override
    public void onProviderDisabled(String provider) {}

    private void initSensors() {
        try {
            sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager != null) {
                accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
                if (accelSensor == null) {
                    accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                }
                if (accelSensor != null) {
                    sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_NORMAL);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Sensor init: " + e.getMessage());
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event == null || event.values == null || isSimulationActive) return;

        float ax = 0, ay = 0, az = 0;
        if (event.sensor.getType() == Sensor.TYPE_LINEAR_ACCELERATION) {
            ax = event.values[0];
            ay = event.values[1];
            az = event.values[2];
        } else if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            final float alpha = 0.8f;
            gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0];
            gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1];
            gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2];
            ax = event.values[0] - gravity[0];
            ay = event.values[1] - gravity[1];
            az = event.values[2] - gravity[2];
        }

        double dynamicAccel = Math.sqrt(ax * ax + ay * ay + az * az);
        long nowNs = event.timestamp;

        if (lastAccelTimestampNs > 0) {
            double dt = (nowNs - lastAccelTimestampNs) * 1e-9;
            if (dt > 0 && dt < 1.0) {
                // Zero-Velocity Update (ZUPT): clamp stationary sensor jitter to 0.0 km/h
                if (dynamicAccel < 0.22 && lastGpsSpeedKmph < 2.0) {
                    currentSpeed = 0.0;
                } else if (lastGpsSpeedKmph > 0.5) {
                    // Complementary filter: blends GPS Doppler ground velocity with accelerometer responsiveness
                    double integrated = lastGpsSpeedKmph + (dynamicAccel * dt * 3.6);
                    currentSpeed = Math.max(0.0, 0.85 * lastGpsSpeedKmph + 0.15 * integrated);
                }
            }
        }
        lastAccelTimestampNs = nowNs;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void initBluetoothLE() {
        try {
            bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
            if (bluetoothAdapter != null && bluetoothAdapter.isEnabled()) {
                connectToSavedDeviceOrScan();
            } else {
                broadcastBleStatus("Bluetooth is OFF. Turn ON Bluetooth to connect Helmet.");
            }
        } catch (Exception e) {
            Log.e(TAG, "BLE Init Error: " + e.getMessage());
        }
    }

    private static class FallbackScanTask implements Runnable {
        private final java.lang.ref.WeakReference<HelmetTrackingService> serviceRef;
        public FallbackScanTask(HelmetTrackingService service) {
            this.serviceRef = new java.lang.ref.WeakReference<>(service);
        }
        @Override
        public void run() {
            HelmetTrackingService svc = serviceRef.get();
            if (svc != null && !svc.isBleConnected) {
                Log.i(TAG, "Direct connect to saved MAC still pending/idle. Initiating BLE background scan...");
                svc.startBleScanning();
            }
        }
    }

    public void connectToSavedDeviceOrScan() {
        try {
            if (bluetoothAdapter == null) {
                bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
            }
            if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
                broadcastBleStatus("Bluetooth is OFF. Turn ON Bluetooth to connect Helmet.");
                return;
            }

            // Check if user has previously paired or connected to a Guardian Helmet MAC
            SharedPreferences prefs = getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE);
            String savedMac = prefs.getString("SAVED_HELMET_MAC", null);
            if (savedMac != null && BluetoothAdapter.checkBluetoothAddress(savedMac)) {
                try {
                    BluetoothDevice device = bluetoothAdapter.getRemoteDevice(savedMac);
                    if (device != null) {
                        Log.i(TAG, "⚡ Attempting immediate direct connect to saved Helmet MAC: " + savedMac);
                        broadcastBleStatus("Reconnecting to saved Helmet (" + savedMac + ")... ⏳");
                        stopScanAndConnect(device, scanCallback);

                        // Fallback: If direct connection to saved MAC doesn't succeed in 4s, trigger active scan
                        new Handler(Looper.getMainLooper()).postDelayed(new FallbackScanTask(this), 4000);
                        return;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed direct connect to saved MAC: " + e.getMessage());
                }
            }

            // If no saved MAC exists yet, start general scan immediately
            startBleScanning();
        } catch (SecurityException e) {
            Log.e(TAG, "BLE Permission: " + e.getMessage());
        }
    }

    private void registerBluetoothStateReceiver() {
        if (bluetoothStateReceiver == null) {
            bluetoothStateReceiver = new BluetoothStateReceiver(this);
            IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            registerReceiver(bluetoothStateReceiver, filter);
        }
    }

    private void unregisterBluetoothStateReceiver() {
        if (bluetoothStateReceiver != null) {
            try {
                unregisterReceiver(bluetoothStateReceiver);
            } catch (Exception ignored) {}
            bluetoothStateReceiver = null;
        }
    }

    public void startBleScanning() {
        try {
            if (bluetoothAdapter == null) {
                bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
            }
            if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
                broadcastBleStatus("Bluetooth is disabled. Turn ON Bluetooth to scan.");
                return;
            }
            BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
            if (scanner == null) {
                new Handler(Looper.getMainLooper()).postDelayed(this::startBleScanning, 1000);
                return;
            }
            broadcastBleStatus("Scanning for Guardian_Helmet BLE... 📡");
            try {
                scanner.stopScan(scanCallback);
            } catch (Exception ignored) {}
            scanner.startScan(scanCallback);
        } catch (SecurityException e) {
            Log.e(TAG, "BLE Permission: " + e.getMessage());
        }
    }

    public void stopScanAndConnect(BluetoothDevice device, HelmetBleScanCallback callback) {
        try {
            if (bluetoothAdapter != null) {
                BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
                if (scanner != null) {
                    try { scanner.stopScan(callback); } catch (Exception ignored) {}
                }
            }
            String devName = "Guardian_Helmet";
            try {
                if (device.getName() != null) devName = device.getName();
            } catch (SecurityException ignored) {}
            broadcastBleStatus("Connecting to " + devName + " ⏳");

            if (bluetoothGatt != null) {
                try { bluetoothGatt.close(); } catch (Exception ignored) {}
                bluetoothGatt = null;
            }

            if (device != null && device.getAddress() != null) {
                getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE).edit()
                    .putString("SAVED_HELMET_MAC", device.getAddress())
                    .apply();
                Log.i(TAG, "Saved Helmet MAC for automatic reconnect: " + device.getAddress());
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                bluetoothGatt = device.connectGatt(this, false, gattCallback);
            }
        } catch (SecurityException e) {
            Log.e(TAG, "GATT Connect Error: " + e.getMessage());
        }
    }

    private Handler gattPollHandler;
    private GattPollingTask gattPollRunnable;
    private BluetoothGatt activeGatt;
    private BluetoothGattCharacteristic activeCharacteristic;

    private static class GattPollingTask implements Runnable {
        private final java.lang.ref.WeakReference<HelmetTrackingService> serviceRef;
        public GattPollingTask(HelmetTrackingService service) {
            this.serviceRef = new java.lang.ref.WeakReference<>(service);
        }
        @Override
        public void run() {
            HelmetTrackingService svc = serviceRef.get();
            if (svc != null && svc.activeGatt != null && svc.activeCharacteristic != null) {
                try {
                    svc.activeGatt.readCharacteristic(svc.activeCharacteristic);
                } catch (SecurityException ignored) {}
                if (svc.gattPollHandler != null && svc.gattPollRunnable != null) {
                    svc.gattPollHandler.postDelayed(this, 180);
                }
            }
        }
    }

    public void startActiveGattPolling(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        this.activeGatt = gatt;
        this.activeCharacteristic = ch;
        if (gattPollHandler == null) {
            gattPollHandler = new Handler(Looper.getMainLooper());
        }
        stopActiveGattPolling();
        gattPollRunnable = new GattPollingTask(this);
        gattPollHandler.postDelayed(gattPollRunnable, 400);
        Log.i(TAG, "Active GATT polling initiated at 180ms interval.");
    }

    public void stopActiveGattPolling() {
        if (gattPollHandler != null && gattPollRunnable != null) {
            gattPollHandler.removeCallbacks(gattPollRunnable);
            gattPollRunnable = null;
        }
    }

    public void parseHelmetSensorData(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) return;
        rawJson = rawJson.trim();
        this.isBleConnected = true;

        try {
            boolean crash = false;
            int alcohol = 0;
            boolean helmet = false;
            double gForce = currentGForce;
            int batt = helmetBatteryPct;

            if (rawJson.startsWith("{")) {
                try {
                    JSONObject json = new JSONObject(rawJson);
                    crash = json.optBoolean("crash", json.optBoolean("c", false)) || json.optInt("crash", json.optInt("c", 0)) == 1;
                    alcohol = json.optInt("alcohol", json.optInt("a", 0));
                    
                    if (json.has("h")) {
                        helmet = (json.optInt("h", 0) == 1) || json.optBoolean("h", false);
                    } else if (json.has("helmet")) {
                        helmet = json.optBoolean("helmet", false) || (json.optInt("helmet", 0) == 1);
                    } else {
                        helmet = false;
                    }
                    gForce = json.optDouble("gForce", json.optDouble("g", 1.0));
                    if (json.has("b")) batt = json.optInt("b", -1);
                    else if (json.has("battery")) batt = json.optInt("battery", -1);
                } catch (Exception parseEx) {
                    // Fallback regex extraction if JSON was truncated by small MTU
                    if (rawJson.contains("\"helmet\":false") || rawJson.contains("\"h\":0") || rawJson.contains("\"h\":false")) helmet = false;
                    else if (rawJson.contains("\"helmet\":true") || rawJson.contains("\"h\":1") || rawJson.contains("\"h\":true")) helmet = true;
                    java.util.regex.Matcher ma = java.util.regex.Pattern.compile("\"a(?:lcohol)?\":(\\d+)").matcher(rawJson);
                    if (ma.find()) alcohol = Integer.parseInt(ma.group(1));
                    java.util.regex.Matcher mg = java.util.regex.Pattern.compile("\"g(?:Force)?\":([0-9.]+)").matcher(rawJson);
                    if (mg.find()) gForce = Double.parseDouble(mg.group(1));
                    if (rawJson.contains("\"crash\":true") || rawJson.contains("\"c\":1") || rawJson.contains("\"c\":true")) crash = true;
                }
            } else if (rawJson.contains("H:") || rawJson.contains("A:") || rawJson.contains("G:")) {
                // Parse key-value: H:1,A:250,G:1.02,C:0
                String[] tokens = rawJson.split(",");
                for (String tok : tokens) {
                    tok = tok.trim().toUpperCase();
                    if (tok.startsWith("H:")) {
                        helmet = tok.substring(2).equals("1") || tok.substring(2).equals("TRUE");
                    } else if (tok.startsWith("A:")) {
                        try { alcohol = Integer.parseInt(tok.substring(2)); } catch (Exception ignored) {}
                    } else if (tok.startsWith("G:")) {
                        try { gForce = Double.parseDouble(tok.substring(2)); } catch (Exception ignored) {}
                    } else if (tok.startsWith("C:")) {
                        crash = tok.substring(2).equals("1") || tok.substring(2).equals("TRUE");
                    }
                }
            }

            isHelmetWorn = helmet;
            currentAlcohol = alcohol;
            currentGForce = gForce;
            helmetBatteryPct = batt;
            if (batt >= 0) {
                lastKnownBatteryPct = batt;
                getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE).edit()
                    .putInt("LAST_HELMET_BATT_PCT", batt)
                    .apply();
            }

            // Build canonical JSON for UI & website
            JSONObject canonical = new JSONObject();
            canonical.put("helmet", isHelmetWorn);
            canonical.put("alcohol", currentAlcohol);
            canonical.put("gForce", currentGForce);
            canonical.put("crash", crash);
            canonical.put("battery", helmetBatteryPct);
            canonical.put("bypassActive", isEmergencyBypassActive);

            Intent intent = new Intent("HELMET_TELEMETRY_UPDATE");
            intent.setPackage(getPackageName());
            intent.putExtra("DATA", canonical.toString());
            sendBroadcast(intent);
            broadcastBypassStatus(null);

            dispatchTelemetryToServer(crash);

            long now = System.currentTimeMillis();
            boolean isCooldownActive = (now - lastCrashSosTimestamp < 60000); // 60s latch prevents duplicate crash alerts

            if ((crash || currentGForce >= sensitivityThresholdG) && !isCrashTriggered && !isCooldownActive) {
                isCrashTriggered = true;
                lastCrashSosTimestamp = now;
                handleCrashImpact(currentGForce);
            } else if (!crash && currentGForce < sensitivityThresholdG && (now - lastCrashSosTimestamp >= 35000)) {
                // Safely re-arm once the ESP32 emergency latch returns to normal (c=0) and buzzer period completes
                isCrashTriggered = false;
            }
        } catch (Exception e) {
            Log.e(TAG, "Sensor parse error: " + e.getMessage());
        }
    }

    private void handleCrashImpact(double peakG) {
        isCrashTriggered = true;
        // Wake up screen immediately even if phone is locked
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock screenWake = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK |
                    PowerManager.ACQUIRE_CAUSES_WAKEUP |
                    PowerManager.ON_AFTER_RELEASE,
                    "Guardian:CrashWakeUpScreen"
                );
                screenWake.acquire(20000L); // 20s screen wake
                Log.i(TAG, "💡 Screen turned ON for crash emergency alert");
            }
        } catch (Exception e) {
            Log.e(TAG, "Crash screen wakeup error: " + e.getMessage());
        }
        triggerEmergencySosSequence(String.format(Locale.US, "HIGH_IMPACT_CRASH (%.1fG >= %.1fG)", peakG, sensitivityThresholdG), peakG);
    }

    public void triggerEmergencySosSequence(String reason, double gForce) {
        Log.e(TAG, "🚨 CRITICAL EMERGENCY SOS: " + reason);

        // Fetch best fresh real coordinates if available
        refreshRealLocation();
        if (currentLat == 0.0 || currentLng == 0.0) {
            SharedPreferences prefs = getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE);
            try {
                if (prefs.contains("LAST_REAL_LAT") && prefs.contains("LAST_REAL_LNG")) {
                    currentLat = Double.parseDouble(prefs.getString("LAST_REAL_LAT", "18.45290"));
                    currentLng = Double.parseDouble(prefs.getString("LAST_REAL_LNG", "73.85530"));
                } else if (prefs.contains("LAST_LAT") && prefs.contains("LAST_LNG")) {
                    currentLat = Double.parseDouble(prefs.getString("LAST_LAT", "18.45290"));
                    currentLng = Double.parseDouble(prefs.getString("LAST_LNG", "73.85530"));
                }
            } catch (Exception ignored) {}
        }

        RiderProfile rider = RiderProfile.load(this);
        List<ContactItem> contacts = ContactStorage.loadContacts(this);

        String latStr = String.format(Locale.US, "%.5f", currentLat);
        String lngStr = String.format(Locale.US, "%.5f", currentLng);
        String mapsUrl = "https://maps.google.com/?q=" + latStr + "," + lngStr;

        // Clean GSM 7-bit single SMS strictly under 160 characters
        String smsBody = "GUARDIAN SOS: " + rider.riderName + 
                         " (Age:" + rider.age + ", Blood:" + rider.bloodGroup + ", Bike:" + rider.vehicleNumber + ")" +
                         " accident at " + latStr + "," + lngStr + 
                         " Map: " + mapsUrl;

        // Post crash event directly to web server /api/sos-history
        postSosEventToServer(rider, gForce, currentLat, currentLng);

        // 1. Send SMS to ALL configured Emergency Contacts
        SmsManager smsManager = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                smsManager = getSystemService(SmsManager.class);
            }
            if (smsManager == null) {
                smsManager = SmsManager.getDefault();
            }
        } catch (Exception ignored) {}

        int smsCount = 0;
        for (int i = 0; i < contacts.size(); i++) {
            ContactItem c = contacts.get(i);
            String safePhone = SecuritySanitizer.sanitizePhone(c.phone);
            if (!safePhone.isEmpty() && smsManager != null) {
                try {
                    smsManager.sendTextMessage(safePhone, null, smsBody, null, null);
                    smsCount++;
                    Log.i(TAG, "SOS SMS sent to: " + c.name + " (" + safePhone + ")");
                } catch (Exception e) {
                    Log.e(TAG, "SMS dispatch error to " + safePhone + ": " + e.getMessage());
                    try {
                        java.util.ArrayList<String> parts = smsManager.divideMessage(smsBody);
                        if (parts.size() > 1) {
                            smsManager.sendMultipartTextMessage(safePhone, null, parts, null, null);
                        } else {
                            smsManager.sendTextMessage(safePhone, null, parts.get(0), null, null);
                        }
                        smsCount++;
                    } catch (Exception ignored) {}
                }
            }
        }

        // 2. Sequential Call Escalation (Calls Primary; if busy/switched off, auto-escalates to secondary, etc.)
        if (callEscalationManager != null) {
            callEscalationManager.startEscalation();
        }

        // 3. Save to Local SOS History
        saveSosHistoryRecord(rider, gForce, contacts.size(), "Escalating All Contacts");

        // 4. Send SOS payload to Web Server
        dispatchTelemetryToServer(true);

        // 5. Broadcast to UI
        Intent sosIntent = new Intent("HELMET_SOS_TRIGGERED");
        sosIntent.setPackage(getPackageName());
        sosIntent.putExtra("REASON", reason);
        sosIntent.putExtra("LAT", currentLat);
        sosIntent.putExtra("LNG", currentLng);
        sosIntent.putExtra("CONTACTS_COUNT", smsCount);
        sendBroadcast(sosIntent);
    }

    private void saveSosHistoryRecord(RiderProfile rider, double gForce, int contactsNotified, String primaryCalled) {
        try {
            SharedPreferences prefs = getSharedPreferences("SmartHelmetPrefs", Context.MODE_PRIVATE);
            String existing = prefs.getString("SOS_HISTORY_LOG", "[]");
            JSONArray arr = new JSONArray(existing);

            JSONObject record = new JSONObject();
            record.put("timestamp", System.currentTimeMillis());
            record.put("riderId", rider.riderId);
            record.put("vehicle", rider.vehicleNumber);
            record.put("lat", currentLat);
            record.put("lng", currentLng);
            record.put("gForce", gForce);
            record.put("contactsCount", contactsNotified);
            record.put("callTarget", primaryCalled);
            record.put("status", "SOS DISPATCHED (CALL ESCALATION + SMS)");

            arr.put(0, record);
            prefs.edit().putString("SOS_HISTORY_LOG", arr.toString()).commit();
        } catch (Exception ignored) {}
    }

    private void postSosEventToServer(RiderProfile rider, double gForce, double lat, double lng) {
        new Thread(() -> {
            try {
                String targetUrl = serverUrl + "/api/sos-history";
                java.net.URL url = new java.net.URL(targetUrl);
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setDoOutput(true);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);

                JSONObject root = new JSONObject();
                root.put("id", "CRASH-" + System.currentTimeMillis());
                root.put("timestamp", System.currentTimeMillis());
                root.put("type", "CRASH_IMPACT");
                JSONObject loc = new JSONObject();
                loc.put("latitude", lat);
                loc.put("longitude", lng);
                root.put("location", loc);
                root.put("gForce", gForce);
                root.put("vehicleNumber", rider != null ? rider.vehicleNumber : "MH-12-AB-1234");
                root.put("riderName", rider != null ? rider.riderName : "Rider");
                root.put("status", "DISPATCHED_SMS_AND_CALLS");

                byte[] input = root.toString().getBytes("utf-8");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(input, 0, input.length);
                }
                int code = conn.getResponseCode();
                Log.i(TAG, "📡 SOS crash event posted to /api/sos-history -> Code " + code);
                conn.disconnect();
            } catch (Exception e) {
                Log.w(TAG, "Could not post to /api/sos-history: " + e.getMessage());
            }
        }).start();
    }

    private void dispatchTelemetryToServer(boolean isCrash) {
        if (serverUrl == null || serverUrl.trim().isEmpty()) return;

        long now = System.currentTimeMillis();
        // Rate-limit continuous BLE streaming to Vercel to ~1Hz (800ms) to prevent socket starvation.
        // Critical emergency crash alerts bypass rate-limiting and send immediately!
        if (!isCrash && (now - lastTelemetryPostTime < 800)) {
            return;
        }
        lastTelemetryPostTime = now;

        try {
            RiderProfile rider = RiderProfile.load(this);
            List<ContactItem> contacts = ContactStorage.loadContacts(this);

            JSONObject root = new JSONObject();
            root.put("rideId", rider.riderId);
            root.put("riderName", rider.riderName);
            root.put("vehicleNumber", rider.vehicleNumber);
            root.put("bloodGroup", rider.bloodGroup);
            root.put("age", rider.age);
            root.put("timestamp", System.currentTimeMillis());
            root.put("bleConnected", isBleConnected); // Top-level flag for API guard

            JSONObject loc = new JSONObject();
            loc.put("latitude", currentLat);
            loc.put("longitude", currentLng);
            loc.put("speedKmph", currentSpeed);
            loc.put("heading", currentHeading);
            loc.put("accuracyMeters", hasRealGpsFix ? currentAccuracy : 3.0);
            loc.put("isRealGps", !isSimulationActive && hasRealGpsFix);
            loc.put("provider", isSimulationActive ? "SIMULATION" : (hasRealGpsFix ? "PHONE_HARDWARE_GPS" : "PHONE_CELL_ESTIMATE"));
            root.put("location", loc);

            JSONObject sens = new JSONObject();
            // Ignition relay is strictly OFF unless motor running is explicitly confirmed:
            // Helmet must be worn, alcohol sober (< 2000 ADC), no crash, and BLE connected!
            boolean isIgnitionActive = isBleConnected && isHelmetWorn && (currentAlcohol < 2000) && !isCrash;
            sens.put("bleConnected", isBleConnected);
            sens.put("helmetWorn", isBleConnected && isHelmetWorn);
            sens.put("alcoholAdc", isBleConnected ? currentAlcohol : 0);
            sens.put("alcoholStatus", isBleConnected 
                ? (currentAlcohol >= 2000 ? "DRUNK / ENGINE LOCKED" : "SAFE / SOBER")
                : "AWAITING HELMET BLE CONNECTION");
            sens.put("totalG", isBleConnected ? currentGForce : 1.0);
            sens.put("gForceX", isBleConnected ? 0.1 : 0.0);
            sens.put("gForceY", isBleConnected ? 0.98 : 0.0);
            sens.put("gForceZ", isBleConnected ? 0.05 : 0.0);
            sens.put("vibrationLevel", (isCrash ? "CRASH" : "NORMAL"));
            sens.put("ignitionRelay", isIgnitionActive || isEmergencyBypassActive);
            sens.put("helmetBatteryPct", helmetBatteryPct);
            sens.put("emergencyBypassActive", isEmergencyBypassActive);
            sens.put("emergencyBypassUsed", emergencyBypassUsed);
            root.put("sensors", sens);

            JSONObject alerts = new JSONObject();
            alerts.put("isCrashDetected", isCrash);
            alerts.put("isManualSosActive", false);
            alerts.put("thresholdG", sensitivityThresholdG);
            root.put("alerts", alerts);

            JSONArray contactsArr = new JSONArray();
            for (int i = 0; i < contacts.size(); i++) {
                contactsArr.put(contacts.get(i).toJson());
            }
            root.put("emergencyContacts", contactsArr);

            TelemetryHttpSender sender = new TelemetryHttpSender(serverUrl, root.toString());
            new Thread(sender).start();
        } catch (Exception e) {
            Log.w(TAG, "Telemetry build error: " + e.getMessage());
        }
    }

    public void broadcastBleStatus(String status) {
        Intent intent = new Intent("HELMET_BLE_STATUS");
        intent.setPackage(getPackageName());
        intent.putExtra("STATUS", status);
        sendBroadcast(intent);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // EMERGENCY BIKE BYPASS OVER BLE (Connects directly to "Guardian_Bike_RX")
    // ─────────────────────────────────────────────────────────────────────────
    public void triggerEmergencyBikeBypass(final boolean enable) {
        if (enable && !isBypassEligible()) {
            broadcastBypassStatus("Bypass locked — Helmet battery is healthy (" + helmetBatteryPct + "%)");
            return;
        }
        try {
            if (bluetoothAdapter == null) bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
            if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
                broadcastBypassStatus("Turn ON Bluetooth to send Emergency Bypass to Bike.");
                return;
            }
            final BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
            if (scanner == null) {
                broadcastBypassStatus("BLE Scanner unavailable.");
                return;
            }
            if (isBikeBypassScanning && bikeBypassScanCallback != null) {
                try { scanner.stopScan(bikeBypassScanCallback); } catch (Exception ignored) {}
            }
            isBikeBypassScanning = true;
            broadcastBypassStatus(enable ? "Scanning for Guardian_Bike_RX..." : "Cancelling bike bypass...");

            bikeBypassScanCallback = new BikeBypassScanCallback(this, enable);
            scanner.startScan(bikeBypassScanCallback);

            // 10-second scan timeout
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if (isBikeBypassScanning) {
                    isBikeBypassScanning = false;
                    try { scanner.stopScan(bikeBypassScanCallback); } catch (Exception ignored) {}
                    broadcastBypassStatus("Guardian_Bike_RX not found nearby.");
                }
            }, 10000);
        } catch (SecurityException e) {
            broadcastBypassStatus("BLE permission missing: " + e.getMessage());
        }
    }

    public void onBikeBypassDeviceFound(BluetoothDevice dev, ScanCallback cb, boolean enable) {
        isBikeBypassScanning = false;
        try {
            if (bluetoothAdapter != null && bluetoothAdapter.getBluetoothLeScanner() != null) {
                bluetoothAdapter.getBluetoothLeScanner().stopScan(cb);
            }
        } catch (SecurityException ignored) {}
        broadcastBypassStatus("Connecting to Guardian_Bike_RX...");
        connectAndWriteBikeBypass(dev, enable);
    }

    public void onBikeBypassWriteComplete(boolean success, boolean enable, int status) {
        if (success) {
            if (enable) {
                isEmergencyBypassActive = true;
                emergencyBypassUsed = true;
                emergencyBypassExpiresAt = System.currentTimeMillis() + (30L * 60L * 1000L);
                broadcastBypassStatus("Emergency Bypass ACTIVE (30 min) — Logged to Cloud");
            } else {
                isEmergencyBypassActive = false;
                emergencyBypassExpiresAt = 0;
                broadcastBypassStatus("Emergency Bypass Deactivated");
            }
            dispatchTelemetryToServer(false);
        } else {
            broadcastBypassStatus("Bike bypass write failed (" + status + ")");
        }
    }

    private void connectAndWriteBikeBypass(BluetoothDevice bikeDevice, final boolean enable) {
        try {
            if (bikeBypassGatt != null) {
                try { bikeBypassGatt.close(); } catch (Exception ignored) {}
                bikeBypassGatt = null;
            }
            BikeBypassGattCallback cb = new BikeBypassGattCallback(this, enable);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bikeBypassGatt = bikeDevice.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            } else {
                bikeBypassGatt = bikeDevice.connectGatt(this, false, cb);
            }
        } catch (SecurityException e) {
            broadcastBypassStatus("Bike BLE connect error: " + e.getMessage());
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try {
            if (heartbeatHandler != null) {
                heartbeatHandler.removeCallbacks(heartbeatRunnable);
                heartbeatHandler = null;
            }
            if (partialWakeLock != null && partialWakeLock.isHeld()) {
                try { partialWakeLock.release(); } catch (Exception ignored) {}
            }
            unregisterBluetoothStateReceiver();
            stopActiveGattPolling();
            isSimulationActive = false;
            if (simulationHandler != null) simulationHandler.removeCallbacks(this);
            if (callEscalationManager != null) callEscalationManager.stopEscalation();
            if (locationManager != null) locationManager.removeUpdates(this);
            if (bluetoothGatt != null) bluetoothGatt.close();
            if (sensorManager != null) {
                try { sensorManager.unregisterListener(this); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
