// main.cpp — banc de test ESP32 : FOTA BLE et Wi-Fi, connexion BLE, transfert Wi-Fi.
//
// Tâches :
//   nimble_host (pile Bluetooth)  -> copie commandes et morceaux de firmware dans g_appQueue
//   app (prio APP_TASK_PRIO)      -> traite la file : commandes, écriture flash, flux DATA
//   wifi (prio WIFI_TASK_PRIO)    -> point d'accès temporaire et serveur TCP, à la demande
//
// Sécurité de mise à jour : un nouveau firmware n'est validé que lorsque l'app s'y connecte.
// Sinon, au bout de OTA_VALIDATE_TIMEOUT_MS, l'ESP32 redémarre et revient à l'ancien.
#include <Arduino.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/task.h>

#include "ble_link.h"
#include "config.h"
#include "messages.h"
#include "ota.h"
#include "protocol.h"
#include "stats.h"
#include "wifi_link.h"

QueueHandle_t g_appQueue = nullptr;

// Arduino : ne pas valider automatiquement un nouveau firmware au démarrage.
extern "C" bool verifyRollbackLater() { return true; }

#ifndef FIRMWARE_PIEGE

static uint32_t s_dataPeriodMs = 0;   // 0 = flux DATA arrêté (par défaut : rien ne tourne)
static uint16_t s_dataSize = DATA_HEADER_SIZE;
static uint32_t s_dataSeq = 0, s_nextData = 0;
static size_t s_otaWindow = 0, s_otaLastAck = 0;
static uint32_t s_otaStart = 0;
static bool s_restart = false;

static void reply(const char *fmt, ...) {
  char buf[160];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  bleNotifyCtrl(buf);
}

static void otaFailed(const char *err) {
  statsOtaResult("ble", false, millis() - s_otaStart, err);
  bleFastConnection(false);
  reply("ERR %s", err);
}

static void handleCommand(char *cmd) {
  unsigned long a = 0, b = 0;
  char md5[40] = "", key[40] = "";

  if (sscanf(cmd, "OTA %lu %39s %39s", &a, md5, key) == 3) {
    const char *err = otaBegin(OTA_BLE, a, md5, key);
    if (err) return reply("ERR %s", err);
    // fenêtre = octets envoyés par l'app avant d'attendre un accusé ; doit tenir dans la file
    size_t chunk = min((size_t)(bleMtu() - 3), (size_t)BLE_MAX_VALUE);
    s_otaWindow = min((size_t)OTA_WINDOW_MAX, (size_t)(APP_QUEUE_LEN - 4) * chunk);
    s_otaLastAck = 0;
    s_otaStart = millis();
    s_dataPeriodMs = 0;   // pas de flux pendant la mise à jour
    bleFastConnection(true);
    return reply("OTA_OK %u", (unsigned)s_otaWindow);
  }
  if (strcmp(cmd, "OTA_END") == 0) {
    const char *err = otaEnd(OTA_BLE);
    if (err) return otaFailed(err);
    statsOtaResult("ble", true, millis() - s_otaStart, nullptr);
    reply("OTA_DONE");
    s_restart = true;
    return;
  }
  if (strcmp(cmd, "OTA_ABORT") == 0) {
    otaAbort(OTA_BLE, "annulee par l'app");
    bleFastConnection(false);
    return reply("OK");
  }
  if (strcmp(cmd, "OTA_OVERFLOW") == 0) {   // interne : la file a débordé
    otaAbort(OTA_BLE, "file pleine");
    return otaFailed("file pleine (fenetre non respectee)");
  }
  if (sscanf(cmd, "DATA %lu %lu", &a, &b) == 2) {
    if (a > 100) a = 100;
    s_dataPeriodMs = a ? 1000 / a : 0;
    size_t maxSize = min((size_t)(bleMtu() - 3), (size_t)BLE_MAX_VALUE);
    s_dataSize = (uint16_t)constrain(b, (unsigned long)DATA_HEADER_SIZE, (unsigned long)maxSize);
    s_dataSeq = 0;
    s_nextData = millis();
    return reply("OK DATA %lu %u", a, s_dataSize);
  }
  if (sscanf(cmd, "PING %lu", &a) == 1) return reply("PONG %lu", a);
  if (strcmp(cmd, "WIFI_ON") == 0) {
    char ssid[33], pass[17];
    const char *err = wifiOpen(ssid, sizeof ssid, pass, sizeof pass);
    if (err) return reply("ERR %s", err);
    return reply("WIFI %s %s %u", ssid, pass, (unsigned)WIFI_PORT);
  }
  if (strcmp(cmd, "WIFI_OFF") == 0) {
    wifiClose();
    return reply("OK");
  }
  if (strcmp(cmd, "REBOOT") == 0) {
    reply("OK");
    s_restart = true;
    return;
  }
  reply("ERR commande inconnue");
}

static void handleOtaData(const uint8_t *data, size_t len) {
  if (otaActive() != OTA_BLE) return;   // déjà en échec : on ignore la suite
  const char *err = otaWrite(OTA_BLE, data, len);
  if (err) return otaFailed(err);
  size_t got = otaReceived();
  if (got - s_otaLastAck >= s_otaWindow || got == otaExpected()) {
    s_otaLastAck = got;
    reply("ACK %u", (unsigned)got);
  }
}

static void sendData() {
  uint8_t pkt[BLE_MAX_VALUE];
  uint32_t now = millis(), heap = ESP.getFreeHeap();
  memcpy(pkt, &s_dataSeq, 4);
  memcpy(pkt + 4, &now, 4);
  memcpy(pkt + 8, &heap, 4);
  memset(pkt + DATA_HEADER_SIZE, 0x55, s_dataSize - DATA_HEADER_SIZE);
  if (bleNotifyData(pkt, s_dataSize)) {
    s_dataSeq++;
    statsDataSent();
  }
}

static void appTask(void *) {
  static Msg m;
  for (;;) {
    TickType_t wait = pdMS_TO_TICKS(500);
    if (s_dataPeriodMs) {
      int32_t d = (int32_t)(s_nextData - millis());
      wait = d > 0 ? pdMS_TO_TICKS(d) : 0;
    }
    if (xQueueReceive(g_appQueue, &m, wait) == pdTRUE) {
      switch (m.type) {
        case MSG_CTRL: {
          char cmd[BLE_MAX_VALUE + 1];
          memcpy(cmd, m.data, m.len);
          cmd[m.len] = 0;
          handleCommand(cmd);
          break;
        }
        case MSG_OTA_DATA: handleOtaData(m.data, m.len); break;
        case MSG_CONNECTED: statsConnected(); break;
        case MSG_READY: otaMarkValid(); break;   // l'app a pu se reconnecter : firmware bon
        case MSG_DISCONNECTED: {
          int reason;
          memcpy(&reason, m.data, 4);
          statsDisconnected(reason);
          s_dataPeriodMs = 0;
          if (otaActive() == OTA_BLE) {
            otaAbort(OTA_BLE, "liaison perdue");
            statsOtaResult("ble", false, millis() - s_otaStart, "liaison perdue");
          }
          break;
        }
      }
    }

    uint32_t now = millis();
    if (s_dataPeriodMs && bleConnected() && (int32_t)(now - s_nextData) >= 0) {
      sendData();
      s_nextData += s_dataPeriodMs;
      if ((int32_t)(now - s_nextData) > (int32_t)(10 * s_dataPeriodMs)) s_nextData = now;   // retard : on recale
    }
    if (otaActive() == OTA_BLE && otaIdleMs() > OTA_IDLE_TIMEOUT_MS) {
      otaAbort(OTA_BLE, "plus de donnees");
      otaFailed("plus de donnees recues");
    }
    if (otaPendingValidation() && now > OTA_VALIDATE_TIMEOUT_MS) {
      Serial.println("[OTA] Aucune connexion de l'app : retour a l'ancien firmware");
      delay(100);
      ESP.restart();   // le chargeur de démarrage remet l'ancien firmware
    }
    static uint32_t s_lastStatus = 0;
    if (STATUS_PRINT_MS && now - s_lastStatus >= STATUS_PRINT_MS) {
      s_lastStatus = now;
      blePrintStatus();
    }
    if (s_restart) {
      vTaskDelay(pdMS_TO_TICKS(800));   // laisse partir la dernière notification
      ESP.restart();
    }
  }
}

void setup() {
  setCpuFrequencyMhz(CPU_MHZ);
  Serial.begin(115200);
  Serial.printf("\n[BANC] Firmware %s sur %s\n", FW_VERSION, CONFIG_IDF_TARGET);
  g_appQueue = xQueueCreate(APP_QUEUE_LEN, sizeof(Msg));
  otaInit();
  statsInit();
  wifiInit();
  bleStart();
  xTaskCreate(appTask, "app", APP_TASK_STACK, nullptr, APP_TASK_PRIO, nullptr);
}

#else   // ---------------------------------------------------------------- FIRMWARE_PIEGE

// Firmware volontairement cassé : démarre mais n'ouvre pas le Bluetooth.
// Il ne peut donc jamais être validé : au bout du délai, l'ESP32 doit revenir à l'ancien.
void setup() {
  Serial.begin(115200);
  otaInit();
  Serial.println("\n[PIEGE] Firmware piege : pas de Bluetooth, retour arriere attendu");
}

#endif

void loop() {
#ifdef FIRMWARE_PIEGE
  if (otaPendingValidation() && millis() > 30000) {
    Serial.println("[PIEGE] Redemarrage : le chargeur doit remettre l'ancien firmware");
    delay(100);
    ESP.restart();
  }
  delay(1000);
#else
  vTaskDelete(nullptr);   // tout tourne dans les tâches
#endif
}
