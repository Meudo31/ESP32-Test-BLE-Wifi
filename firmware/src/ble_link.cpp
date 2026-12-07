// ble_link.cpp — serveur Bluetooth LE.
// Règle : les callbacks NimBLE ne font que copier dans la file g_appQueue (sans attendre).
// Tout le travail (flash, réponses) est fait par la tâche principale.
#include "ble_link.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <esp_mac.h>
#include <string.h>

#include "config.h"
#include "messages.h"
#include "protocol.h"
#include "stats.h"

static NimBLEServer *s_server = nullptr;
static NimBLECharacteristic *s_ctrl = nullptr;
static NimBLECharacteristic *s_data = nullptr;
static volatile uint16_t s_conn = BLE_HS_CONN_HANDLE_NONE;
static char s_name[24];

// Copie dans la file sans bloquer la pile Bluetooth. Une file pleine est une erreur
// de protocole (l'app n'a pas respecté la fenêtre) : on prévient la tâche principale.
static void post(MsgType type, const uint8_t *data, size_t len) {
  static Msg m;   // callbacks NimBLE : toujours dans la même tâche, pas de concurrence
  m.type = type;
  m.len = (uint16_t)(len > sizeof(m.data) ? sizeof(m.data) : len);
  if (len) memcpy(m.data, data, m.len);
  if (xQueueSend(g_appQueue, &m, 0) != pdTRUE) {
    Serial.println("[BLE] File pleine : message perdu");
    if (type == MSG_OTA_DATA) {
      // signale la perte : la tâche principale annulera la mise à jour
      m.type = MSG_CTRL;
      const char *t = "OTA_OVERFLOW";
      m.len = strlen(t);
      memcpy(m.data, t, m.len);
      xQueueSendToFront(g_appQueue, &m, 0);
    }
  }
}

// ---------------------------------------------------------------- callbacks

class ServerCb : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer *srv, NimBLEConnInfo &info) override {
    s_conn = info.getConnHandle();
    Serial.printf("[BLE] Connecte : %s\n", info.getAddress().toString().c_str());
    srv->updateConnParams(s_conn, BLE_CONN_MIN, BLE_CONN_MAX, 0, BLE_SUPERVISION_TIMEOUT);
    post(MSG_CONNECTED, nullptr, 0);
  }
  void onDisconnect(NimBLEServer *, NimBLEConnInfo &, int reason) override {
    s_conn = BLE_HS_CONN_HANDLE_NONE;
    Serial.printf("[BLE] Deconnecte (raison 0x%03X)\n", reason);
    uint8_t r[4];
    memcpy(r, &reason, 4);
    post(MSG_DISCONNECTED, r, 4);
    // la publicité repart toute seule (advertiseOnDisconnect) : aucune relance manuelle
  }
  void onMTUChange(uint16_t mtu, NimBLEConnInfo &) override {
    Serial.printf("[BLE] MTU %u\n", mtu);
  }
  void onConnParamsUpdate(NimBLEConnInfo &info) override {
    Serial.printf("[BLE] Intervalle %.2f ms\n", info.getConnInterval() * 1.25f);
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

class InfoCb : public NimBLECharacteristicCallbacks {
  void onRead(NimBLECharacteristic *c, NimBLEConnInfo &info) override {
    int8_t rssi = 0;
    ble_gap_conn_rssi(info.getConnHandle(), &rssi);
    statsSetLink(info.getMTU(), info.getConnInterval(), rssi);
    static char json[BLE_MAX_VALUE];
    size_t n = statsJson(json, sizeof json);
    c->setValue((const uint8_t *)json, n);
  }
};

// ---------------------------------------------------------------- API

void bleStart() {
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  snprintf(s_name, sizeof s_name, "%s%02X%02X", BLE_NAME_PREFIX, mac[4], mac[5]);

  NimBLEDevice::init(s_name);
  NimBLEDevice::setMTU(517);
  NimBLEDevice::setPower(BLE_TX_POWER_DBM);

  s_server = NimBLEDevice::createServer();
  s_server->setCallbacks(new ServerCb());
  s_server->advertiseOnDisconnect(true);

  NimBLEService *svc = s_server->createService(UUID_SERVICE);
  s_ctrl = svc->createCharacteristic(UUID_CTRL, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::NOTIFY);
  s_ctrl->setCallbacks(new CtrlCb());
  NimBLECharacteristic *ota = svc->createCharacteristic(UUID_OTA_DATA, NIMBLE_PROPERTY::WRITE_NR);
  ota->setCallbacks(new OtaDataCb());
  s_data = svc->createCharacteristic(UUID_DATA, NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic *info = svc->createCharacteristic(UUID_INFO, NIMBLE_PROPERTY::READ);
  info->setCallbacks(new InfoCb());
  s_server->start();

  // Annonce : UUID du service ; le nom va dans la réponse au scan (31 octets max chacun).
  NimBLEAdvertising *adv = NimBLEDevice::getAdvertising();
  NimBLEAdvertisementData ad, sr;
  ad.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  ad.addServiceUUID(NimBLEUUID(UUID_SERVICE));
  sr.setName(s_name);
  adv->setAdvertisementData(ad);
  adv->setScanResponseData(sr);
  adv->setMinInterval(BLE_ADV_INTERVAL_MS * 1000 / 625);
  adv->setMaxInterval(BLE_ADV_INTERVAL_MS * 1000 / 625 + 16);
  bool ok = adv->start();
  Serial.printf("[BLE] Adresse %s, puissance %d dBm, annonce %s : %s\n",
                NimBLEDevice::getAddress().toString().c_str(), NimBLEDevice::getPower(), ok ? "demarree" : "EN ECHEC", s_name);
}

bool bleConnected() { return s_conn != BLE_HS_CONN_HANDLE_NONE; }
uint16_t bleMtu() {
  uint16_t c = s_conn;
  return c == BLE_HS_CONN_HANDLE_NONE ? 23 : ble_att_mtu(c);
}
const char *bleName() { return s_name; }

void bleNotifyCtrl(const char *text) {
  if (!bleConnected() || !s_ctrl) return;
  if (!s_ctrl->notify((const uint8_t *)text, strlen(text))) statsNotifyFailed();
}

bool bleNotifyData(const uint8_t *data, size_t len) {
  if (!bleConnected() || !s_data) return false;
  bool ok = s_data->notify(data, len);
  if (!ok) statsNotifyFailed();
  return ok;
}

void bleFastConnection(bool fast) {
  uint16_t c = s_conn;
  if (c == BLE_HS_CONN_HANDLE_NONE || !s_server) return;
  if (fast) s_server->updateConnParams(c, BLE_CONN_FAST_MIN, BLE_CONN_FAST_MAX, 0, BLE_SUPERVISION_TIMEOUT);
  else s_server->updateConnParams(c, BLE_CONN_MIN, BLE_CONN_MAX, 0, BLE_SUPERVISION_TIMEOUT);
}

void blePrintStatus() {
  Serial.printf("[BLE] %s  adresse %s  puissance %d dBm  %s\n", s_name, NimBLEDevice::getAddress().toString().c_str(),
                NimBLEDevice::getPower(),
                bleConnected() ? "connecte"
                : NimBLEDevice::getAdvertising()->isAdvertising() ? "en annonce" : "ANNONCE ARRETEE");
}
