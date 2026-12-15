/**
 * ============================================================================
 * GUARDIAN SMART HELMET - BIKE RECEIVER & IGNITION MOTOR CONTROLLER
 * Target Hardware: ESP32 DevKit V1 (30-Pin)
 * Relay Module: 5V Active-LOW (JQC-3FF-S-Z) via OUTPUT_OPEN_DRAIN
 * Power Source for ESP32: 5V USB / Power Bank / Buck Converter
 * Power Source for Motor: Isolated 1200mAh Li-ion Battery (3.7V - 4.2V)
 * ============================================================================
 */

#include <esp_now.h>
#include <WiFi.h>
#include <esp_wifi.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>

// PIN ASSIGNMENTS
#define IGNITION_SWITCH_PIN 4   // Temporary Ignition Key Switch (INPUT_PULLUP to GND)
#define MOTOR_PIN           18  // Relay IN Pin (Active-LOW via Open-Drain)
#define STATUS_LED_PIN      2   // Built-in Blue LED indicator

// ACTIVE-LOW RELAY LOGIC (Fixes 5V Relay + 3.3V ESP32 Stuck-ON Issue)
#define RELAY_ON   LOW          // Pulls IN to GND -> Relay clicks ON (Motor Runs)
#define RELAY_OFF  HIGH         // Floats pin (Open-Drain) -> Relay turns OFF (Motor Stops)

// SAFETY THRESHOLDS
const int ALCOHOL_THRESHOLD_ADC       = 1400;  // >= 1400 ADC = Intoxicated / Engine Locked (Matches Helmet TX)
const unsigned long HELMET_TIMEOUT_MS = 2500;  // Lock motor if helmet signal is lost
const unsigned long EMERGENCY_BYPASS_DURATION_MS = 30UL * 60UL * 1000UL; // 30-min single-ride emergency bypass

// BLE DEFINITIONS FOR EMERGENCY BATTERY BYPASS (Distinct from Helmet "Guardian_Helmet")
#define BIKE_BLE_NAME          "Guardian_Bike_RX"
#define BIKE_SERVICE_UUID      "5fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define BIKE_CHAR_UUID         "ceb5483e-36e1-4688-b7f5-ea07361b26a8"

BLEServer* pBikeServer = NULL;
BLECharacteristic* pBikeCharacteristic = NULL;
bool bikeBleConnected = false;
bool emergencyBypassActive = false;
unsigned long emergencyBypassStartMs = 0;

// PAIRED HELMET TRANSMITTER MAC ADDRESS (00:70:07:E6:F4:68)
const uint8_t transmitterMAC[] = {0x00, 0x70, 0x07, 0xE6, 0xF4, 0x68};

// OPTIONAL OLED DISPLAY (128x64 I2C)
#define SCREEN_WIDTH 128
#define SCREEN_HEIGHT 64
Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, -1);
bool oledAvailable = false;

// TELEMETRY PACKET MATCHING HELMET TRANSMITTER
struct GuardianTelemetryPacket {
  bool helmetWorn;       // true = Worn on head, false = Removed
  int alcoholAdc;        // Raw MQ-3 reading (0 - 4095)
  float totalG;          // Vector G-force impact
  bool isCrashTriggered; // True if crash confirmed
};

GuardianTelemetryPacket helmetData = {false, 0, 1.0, false};
unsigned long lastPacketReceived = 0;
bool motorRunning = false;

// ESP-NOW Receive Callback (Compatible with ESP32 Core 2.x & 3.x)
#if defined(ESP_ARDUINO_VERSION_MAJOR) && (ESP_ARDUINO_VERSION_MAJOR >= 3)
void OnDataRecv(const esp_now_recv_info_t *info, const uint8_t *incomingData, int len) {
  const uint8_t *senderMac = info->src_addr;
#else
void OnDataRecv(const uint8_t *mac, const uint8_t *incomingData, int len) {
  const uint8_t *senderMac = mac;
#endif
  // Security Check: Only accept packets from the paired Helmet Transmitter MAC
  if (memcmp(senderMac, transmitterMAC, 6) != 0) {
    return;
  }

  if (len == sizeof(GuardianTelemetryPacket)) {
    memcpy(&helmetData, incomingData, sizeof(helmetData));
    lastPacketReceived = millis();

    // Instant Zero-Delay Crash Cutoff (< 5ms)
    if (helmetData.isCrashTriggered) {
      emergencyBypassActive = false;
      digitalWrite(MOTOR_PIN, RELAY_OFF);
      digitalWrite(STATUS_LED_PIN, LOW);
      motorRunning = false;
    }
  }
}

class BikeServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* pServer) {
    bikeBleConnected = true;
    Serial.println("📱 [BIKE BLE] Guardian APK connected for Emergency Bypass check.");
  }
  void onConnect(BLEServer* pServer, esp_ble_gatts_cb_param_t* param) {
    bikeBleConnected = true;
    Serial.println("📱 [BIKE BLE] Guardian APK connected (Core 3.x).");
  }
  void onDisconnect(BLEServer* pServer) {
    bikeBleConnected = false;
    Serial.println("📱 [BIKE BLE] APK disconnected. Restarting advertising...");
    delay(80);
    BLEDevice::startAdvertising();
  }
  void onDisconnect(BLEServer* pServer, esp_ble_gatts_cb_param_t* param) {
    bikeBleConnected = false;
    Serial.println("📱 [BIKE BLE] APK disconnected (Core 3.x). Restarting advertising...");
    delay(80);
    BLEDevice::startAdvertising();
  }
};

class BikeCharCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* pChar) {
    String cmd = String(pChar->getValue().c_str());
    cmd.trim();
    Serial.printf("🔐 [BIKE BLE] Received command: %s\n", cmd.c_str());

    if (cmd.startsWith("BYPASS_ON:GUARDIAN_LOW_BATT")) {
      emergencyBypassActive = true;
      emergencyBypassStartMs = millis();
      pChar->setValue("BYPASS_ACTIVE");
      pChar->notify();
      Serial.println("⚡ [EMERGENCY BYPASS] Activated for 30 minutes (Helmet battery dead/low).");
    } else if (cmd == "BYPASS_OFF") {
      emergencyBypassActive = false;
      pChar->setValue("BYPASS_OFF");
      pChar->notify();
      Serial.println("🔒 [EMERGENCY BYPASS] Deactivated by APK.");
    }
  }
};

void initBikeBLE() {
  BLEDevice::init(BIKE_BLE_NAME);
  pBikeServer = BLEDevice::createServer();
  pBikeServer->setCallbacks(new BikeServerCallbacks());

  BLEService* pService = pBikeServer->createService(BIKE_SERVICE_UUID);
  pBikeCharacteristic = pService->createCharacteristic(
    BIKE_CHAR_UUID,
    BLECharacteristic::PROPERTY_READ |
    BLECharacteristic::PROPERTY_WRITE |
    BLECharacteristic::PROPERTY_NOTIFY
  );
  pBikeCharacteristic->addDescriptor(new BLE2902());
  pBikeCharacteristic->setCallbacks(new BikeCharCallbacks());
  pBikeCharacteristic->setValue("LOCKED");

  pService->start();
  BLEAdvertising* pAdvertising = BLEDevice::getAdvertising();
  pAdvertising->addServiceUUID(BIKE_SERVICE_UUID);
  pAdvertising->setScanResponse(true);
  pAdvertising->setMinPreferred(0x12);
  pAdvertising->setMaxPreferred(0x40);
  BLEDevice::startAdvertising();
  Serial.println("📡 [BIKE BLE] Advertising 'Guardian_Bike_RX' for Emergency Battery Bypass.");
}

void updateOledDisplay(bool switchOn, bool isDrunk, bool isSafe, const char* lockReason) {
  if (!oledAvailable) return;

  display.clearDisplay();
  display.setTextColor(WHITE);

  // Header
  display.setTextSize(1);
  display.setCursor(10, 0);
  display.println("GUARDIAN BIKE UNIT");
  display.drawLine(0, 10, 127, 10, WHITE);

  // Line 1: Ignition Switch
  display.setCursor(0, 15);
  display.printf("SWITCH : %s", switchOn ? "ON [CLOSED]" : "OFF [OPEN]");

  // Line 2: Helmet Status
  display.setCursor(0, 26);
  display.printf("HELMET : %s", helmetData.helmetWorn ? "WORN [OK]" : "REMOVED [X]");

  // Line 3: Alcohol
  display.setCursor(0, 37);
  display.printf("ALCOHOL: %4d (%s)", helmetData.alcoholAdc, isDrunk ? "DRUNK!" : "SOBER");

  // Line 4: Motor Status Bar
  display.setCursor(0, 49);
  if (motorRunning) {
    display.println("MOTOR  : >> RUNNING <<");
  } else {
    display.printf("MOTOR  : LOCKED (%s)", lockReason);
  }

  display.display();
}

void setup() {
  Serial.begin(115200);
  delay(500);

  Serial.println("\n=======================================================");
  Serial.println("  🏍️  GUARDIAN BIKE RECEIVER & MOTOR IGNITION CONTROLLER");
  Serial.println("  \"Smart Alcohol & Helmet Interlock for DC Motor\"");
  Serial.println("=======================================================");

  // 1. Digital GPIO Configuration
  pinMode(IGNITION_SWITCH_PIN, INPUT_PULLUP);
  pinMode(MOTOR_PIN, OUTPUT_OPEN_DRAIN);  // Open-Drain allows 5V Active-LOW relay to turn OFF
  pinMode(STATUS_LED_PIN, OUTPUT);

  // Default state: Motor and LED completely OFF
  digitalWrite(MOTOR_PIN, RELAY_OFF);
  digitalWrite(STATUS_LED_PIN, LOW);

  // 2. Optional OLED Display (With I2C Timeout to prevent freeze)
  Wire.begin(21, 22);
  Wire.setTimeOut(100);
  if (display.begin(SSD1306_SWITCHCAPVCC, 0x3C)) {
    oledAvailable = true;
    display.clearDisplay();
    display.setTextColor(WHITE);
    display.setTextSize(1);
    display.setCursor(12, 18);
    display.println("GUARDIAN RECEIVER");
    display.setCursor(8, 35);
    display.println("Waiting for Helmet...");
    display.display();
    Serial.println("✅ OLED Display 128x64 Initialized.");
  } else {
    Serial.println("ℹ️  OLED Display not detected (operating in standalone mode).");
  }

  // 3. Initialize ESP-NOW Radio (Disable Wi-Fi power save for clean BLE coexistence)
  WiFi.mode(WIFI_STA);
  esp_wifi_set_ps(WIFI_PS_NONE);
  WiFi.disconnect();

  Serial.print("📡 Receiver MAC Address (Put this in Transmitter): ");
  Serial.println(WiFi.macAddress());

  if (esp_now_init() != ESP_OK) {
    Serial.println("❌ [ERROR] ESP-NOW initialization failed!");
  } else {
    Serial.printf("✅ ESP-NOW Radio Active. Paired strictly to Helmet MAC: %02X:%02X:%02X:%02X:%02X:%02X\n",
                  transmitterMAC[0], transmitterMAC[1], transmitterMAC[2],
                  transmitterMAC[3], transmitterMAC[4], transmitterMAC[5]);
    esp_now_register_recv_cb(OnDataRecv);
  }

  // 4. Initialize BLE Peripheral for Emergency Battery Bypass
  initBikeBLE();

  Serial.println("🚀 Receiver Ready. Turn switch ON when wearing helmet & sober to start motor.\n");
}

void loop() {
  unsigned long now = millis();

  // -------------------------------------------------------------
  // 1. READ PHYSICAL IGNITION KEY SWITCH
  // -------------------------------------------------------------
  // INPUT_PULLUP: Switch ON connects pin to GND -> LOW
  bool switchOn = (digitalRead(IGNITION_SWITCH_PIN) == LOW);

  // -------------------------------------------------------------
  // 2. EVALUATE WIRELESS HELMET TELEMETRY
  // -------------------------------------------------------------
  bool helmetConnected = (now - lastPacketReceived < HELMET_TIMEOUT_MS);
  bool helmetWorn      = helmetConnected && helmetData.helmetWorn;
  bool isDrunk         = helmetConnected && (helmetData.alcoholAdc >= ALCOHOL_THRESHOLD_ADC);
  bool isCrash         = helmetConnected && helmetData.isCrashTriggered;

  // Auto-expire 30-min Emergency Bypass, or auto-resume normal Helmet Interlock if valid helmet returns
  if (emergencyBypassActive) {
    if (isCrash || (now - emergencyBypassStartMs >= EMERGENCY_BYPASS_DURATION_MS)) {
      emergencyBypassActive = false;
      Serial.println("🔒 [EMERGENCY BYPASS] Expired or cancelled by crash.");
    } else if (helmetConnected && helmetWorn && !isDrunk) {
      emergencyBypassActive = false;
      Serial.println("🪖 [EMERGENCY BYPASS] Live sober helmet detected — resuming normal interlock.");
    }
  }

  // Safe condition: Switch ON + No Crash + ((Helmet Worn + Sober) OR Emergency Bypass Active)
  bool safeToRun = switchOn && !isCrash && ((helmetWorn && !isDrunk) || emergencyBypassActive);

  const char* lockReason = "SAFE";

  // -------------------------------------------------------------
  // 3. MOTOR IGNITION CONTROL LOGIC
  // -------------------------------------------------------------
  if (switchOn) {
    if (safeToRun) {
      // ALL CLEAR: Start the motor from isolated 1200mAh Li-ion battery
      digitalWrite(MOTOR_PIN, RELAY_ON);
      digitalWrite(STATUS_LED_PIN, HIGH);
      motorRunning = true;
      lockReason = emergencyBypassActive ? "BYPASS" : "RUN";
    } else {
      // SWITCH IS ON, BUT SAFETY FAILED -> KEEP MOTOR OFF
      digitalWrite(MOTOR_PIN, RELAY_OFF);
      motorRunning = false;

      // Determine Lockout Reason for display & serial
      if (isCrash) {
        lockReason = "CRASH";
      } else if (isDrunk) {
        lockReason = "DRUNK";
      } else if (!helmetWorn) {
        lockReason = "NO HELMET";
      } else if (!helmetConnected) {
        lockReason = "NO HELMET SIGNAL";
      }

      // Fast warning blink on built-in LED (5Hz) to show lockout
      digitalWrite(STATUS_LED_PIN, (now / 100) % 2 == 0 ? HIGH : LOW);
    }
  } else {
    // Switch is OFF -> Motor OFF, LED OFF
    digitalWrite(MOTOR_PIN, RELAY_OFF);
    digitalWrite(STATUS_LED_PIN, LOW);
    motorRunning = false;
    lockReason = "SWITCH OFF";
  }

  // -------------------------------------------------------------
  // 4. PERIODIC SERIAL & OLED STATUS (Every 250ms)
  // -------------------------------------------------------------
  static unsigned long lastLog = 0;
  if (now - lastLog >= 250) {
    lastLog = now;

    Serial.printf("[BIKE RECEIVER] Switch: %-3s | Helmet: %-7s | Alcohol: %4d (%-5s) | Signal: %-7s | Motor: %s\n",
                  switchOn ? "ON" : "OFF",
                  helmetWorn ? "WORN" : "REMOVED",
                  helmetData.alcoholAdc,
                  isDrunk ? "DRUNK" : "SOBER",
                  helmetConnected ? "ONLINE" : "OFFLINE",
                  motorRunning ? "🟢 RUNNING" : (switchOn ? "🛑 LOCKED" : "⚪ OFF"));

    updateOledDisplay(switchOn, isDrunk, safeToRun, lockReason);
  }

  delay(20);
}