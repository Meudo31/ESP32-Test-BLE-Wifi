// ble.cpp — serveur Bluetooth LE : un service, 4 caractéristiques (voir config.h).
// Les callbacks NimBLE tournent dans la tâche de la pile Bluetooth : ils ne font que copier
// dans g_appQueue, sans jamais attendre. La publicité repart seule après une déconnexion.
#include "ble.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <esp_mac.h>
#include <esp_ota_ops.h>

#include "app.h"
#include "ota.h"
#include "wifi.h"

volatile uint16_t g_bleConn = BLE_HS_CONN_HANDLE_NONE;
char g_bleName[24];

static NimBLEServer *s_server;
static NimBLECharacteristic *s_ctrl, *s_data;
static uint32_t s_connections, s_disconnections;
static int s_reasons[4];   // 4 dernières raisons de coupure, la plus récente en premier

// Copie dans la file sans bloquer la pile Bluetooth. Toujours appelée depuis la même tâche.
static void post(MsgType type, const uint8_t *data, size_t len) {
  static Msg m;
  m.type = type;
  m.len = len;
  memcpy(m.data, data, len);
  if (xQueueSend(g_appQueue, &m, 0) == pdTRUE) return;
  // File pleine : l'app n'a pas respecté la fenêtre. On le signale en tête de file.
  Serial.println("[BLE] File pleine : message perdu");
  m.type = MSG_OVERFLOW;
  m.len = 0;
  xQueueSendToFront(g_appQueue, &m, 0);
}

class ServerCb : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer *srv, NimBLEConnInfo &info) override {
    g_bleConn = info.getConnHandle();
    s_connections++;
    Serial.printf("[BLE] Connecte : %s\n", info.getAddress().toString().c_str());
    srv->updateConnParams(g_bleConn, BLE_CONN_MIN, BLE_CONN_MAX, 0, BLE_TIMEOUT);
  }
  void onDisconnect(NimBLEServer *, NimBLEConnInfo &, int reason) override {
    g_bleConn = BLE_HS_CONN_HANDLE_NONE;
    s_disconnections++;
    memmove(&s_reasons[1], &s_reasons[0], 3 * sizeof(int));
    s_reasons[0] = reason;
    Serial.printf("[BLE] Deconnecte (raison 0x%03X)\n", reason);
    post(MSG_DISCONNECTED, nullptr, 0);
  }
};

class CtrlCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic *c, NimBLEConnInfo &) override {
    NimBLEAttValue v = c->getValue();
    post(MSG_CTRL, v.data(), v.size());
  }
  void onSubscribe(NimBLECharacteristic *, NimBLEConnInfo &, uint16_t sub) override {
    if (sub) post(MSG_READY, nullptr, 0);
  }
};

class OtaDataCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic *c, NimBLEConnInfo &) override {
    NimBLEAttValue v = c->getValue();
    post(MSG_OTA_DATA, v.data(), v.size());
  }
};

// INFO : état complet en JSON, construit à chaque lecture. Clés courtes : 512 octets au plus.
class InfoCb : public NimBLECharacteristicCallbacks {
  void onRead(NimBLECharacteristic *c, NimBLEConnInfo &info) override {
    int8_t rssi = 0;
    ble_gap_conn_rssi(info.getConnHandle(), &rssi);
    const esp_partition_t *run = esp_ota_get_running_partition();
    const esp_partition_t *bad = esp_ota_get_last_invalid_partition();
    const char *rst;
    switch (esp_reset_reason()) {
      case ESP_RST_POWERON: rst = "alimentation"; break;
      case ESP_RST_SW: rst = "logiciel"; break;
      case ESP_RST_PANIC: rst = "plantage"; break;
      case ESP_RST_INT_WDT:
      case ESP_RST_TASK_WDT:
      case ESP_RST_WDT: rst = "chien de garde"; break;
      case ESP_RST_BROWNOUT: rst = "tension trop basse"; break;
      default: rst = "autre"; break;
    }
    auto stack = [](const char *task) {
      TaskHandle_t h = xTaskGetHandle(task);
      return h ? (unsigned)uxTaskGetStackHighWaterMark(h) : 0u;
    };
    static char json[BLE_MAX_VALUE];
    int n = snprintf(json, sizeof json,
        "{\"n\":\"%s\",\"fw\":\"%s\",\"chip\":\"%s\",\"part\":\"%s\",\"val\":%d,\"rbp\":\"%s\","
        "\"boots\":%lu,\"rst\":\"%s\",\"up\":%lu,\"heap\":%u,\"hmin\":%u,"
        "\"st_app\":%u,\"st_wifi\":%u,\"st_ble\":%u,\"conn\":%lu,\"disc\":%lu,\"why\":[%d,%d,%d,%d],"
        "\"mtu\":%u,\"itv\":%.2f,\"rssi\":%d,\"wifi\":%d,\"ota\":\"%s\"}",
        g_bleName, FW_VERSION, CONFIG_IDF_TARGET, run->label, g_otaPending ? 1 : 0, bad ? bad->label : "",
        (unsigned long)g_boots, rst, (unsigned long)(millis() / 1000), (unsigned)ESP.getFreeHeap(),
        (unsigned)ESP.getMinFreeHeap(), stack("app"), stack("wifi"), stack("nimble_host"),
        (unsigned long)s_connections, (unsigned long)s_disconnections, s_reasons[0], s_reasons[1], s_reasons[2],
        s_reasons[3], info.getMTU(), info.getConnInterval() * 1.25f, rssi, g_wifiOpen ? 1 : 0, g_otaLast);
    c->setValue((const uint8_t *)json, n > 0 && n < (int)sizeof json ? n : 0);
  }
};

void bleStart() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  snprintf(g_bleName, sizeof g_bleName, "%s%02X%02X", NAME_PREFIX, mac[4], mac[5]);

  NimBLEDevice::init(g_bleName);
  NimBLEDevice::setMTU(517);
  NimBLEDevice::setPower(BLE_TX_POWER_DBM);

  s_server = NimBLEDevice::createServer();
  s_server->setCallbacks(new ServerCb());
  s_server->advertiseOnDisconnect(true);
  NimBLEService *svc = s_server->createService(UUID_SERVICE);
  s_ctrl = svc->createCharacteristic(UUID_CTRL, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::NOTIFY);
  s_ctrl->setCallbacks(new CtrlCb());
  svc->createCharacteristic(UUID_OTA_DATA, NIMBLE_PROPERTY::WRITE_NR)->setCallbacks(new OtaDataCb());
  s_data = svc->createCharacteristic(UUID_DATA, NIMBLE_PROPERTY::NOTIFY);
  svc->createCharacteristic(UUID_INFO, NIMBLE_PROPERTY::READ)->setCallbacks(new InfoCb());
  s_server->start();

  // Annonce : UUID du service, et le nom dans la réponse au scan (31 octets au plus chacun).
  NimBLEAdvertisementData ad, sr;
  ad.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  ad.addServiceUUID(NimBLEUUID(UUID_SERVICE));
  sr.setName(g_bleName);
  NimBLEAdvertising *adv = NimBLEDevice::getAdvertising();
  adv->setAdvertisementData(ad);
  adv->setScanResponseData(sr);
  adv->setMinInterval(BLE_ADV_INTERVAL_MS * 1000 / 625);
  adv->setMaxInterval(BLE_ADV_INTERVAL_MS * 1000 / 625 + 16);
  Serial.printf("[BLE] %s, adresse %s, annonce %s\n", g_bleName, NimBLEDevice::getAddress().toString().c_str(),
                adv->start() ? "demarree" : "EN ECHEC");
}

bool bleNotify(BleChar ch, const void *data, size_t len) {
  if (g_bleConn == BLE_HS_CONN_HANDLE_NONE) return false;
  return (ch == BLE_CTRL ? s_ctrl : s_data)->notify((const uint8_t *)data, len);
}

void bleFast(bool fast) {
  uint16_t c = g_bleConn;
  if (c == BLE_HS_CONN_HANDLE_NONE) return;
  if (fast) s_server->updateConnParams(c, BLE_FAST_MIN, BLE_FAST_MAX, 0, BLE_TIMEOUT);
  else s_server->updateConnParams(c, BLE_CONN_MIN, BLE_CONN_MAX, 0, BLE_TIMEOUT);
}

uint16_t bleMtu() {
  uint16_t c = g_bleConn;
  return c == BLE_HS_CONN_HANDLE_NONE ? 23 : ble_att_mtu(c);
}
