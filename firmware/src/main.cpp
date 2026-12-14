// main.cpp — banc de test ESP32 : mise à jour par Bluetooth et Wi-Fi, liaison Bluetooth, transfert Wi-Fi.
//
// Tâches FreeRTOS :
//   nimble_host  pile Bluetooth : ses callbacks copient commandes et morceaux de firmware dans g_appQueue
//   app          traite g_appQueue : commandes, écriture du firmware reçu par Bluetooth, flux DATA
//   wifi         point d'accès et serveur TCP, réveillée par notification quand l'app demande le Wi-Fi
//
// Sécurité de mise à jour : un nouveau firmware n'est validé que lorsque l'app s'y reconnecte.
// Sinon, au bout de OTA_VALIDATE_MS, l'ESP32 redémarre et le chargeur remet l'ancien.
#include <Arduino.h>
#include <Preferences.h>
#include <esp_ota_ops.h>

#include "app.h"
#include "ble.h"
#include "ota.h"
#include "wifi.h"

QueueHandle_t g_appQueue;
uint32_t g_boots;

// Arduino : ne pas valider tout seul un firmware fraîchement installé (c'est l'app qui le fait).
extern "C" bool verifyRollbackLater() { return true; }

#ifndef FIRMWARE_PIEGE

// Réponse texte sur CTRL.
static void reply(const char *fmt, ...) {
  char buf[96];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(buf, sizeof buf, fmt, ap);
  va_end(ap);
  bleNotify(BLE_CTRL, buf, n);
}

// Mise à jour Bluetooth en échec : on revient à l'intervalle normal et on prévient l'app.
static void otaFailed(const char *why) {
  otaAbort(OTA_BLE, why);
  bleFast(false);
  reply("ERR %s", why);
}

static void appTask(void *) {
  static Msg m;                    // static : 520 octets hors de la pile
  uint32_t dataPeriod = 0;         // flux DATA : 0 = arrêté
  uint32_t dataNext = 0, dataSeq = 0;
  uint16_t dataSize = 12;
  size_t otaWindow = 0, otaAcked = 0;
  bool restart = false;

  for (;;) {
    // Attente du prochain message, ou du prochain paquet DATA s'il y a un flux.
    TickType_t wait = pdMS_TO_TICKS(500);
    if (dataPeriod) wait = (int32_t)(dataNext - millis()) > 0 ? pdMS_TO_TICKS(dataNext - millis()) : 0;

    if (xQueueReceive(g_appQueue, &m, wait) == pdTRUE) {
      if (m.type == MSG_CTRL) {
        char cmd[BLE_MAX_VALUE + 1], md5[40] = "", key[40] = "";
        unsigned long a = 0, b = 0;
        memcpy(cmd, m.data, m.len);
        cmd[m.len] = 0;

        if (sscanf(cmd, "OTA %lu %39s %39s", &a, md5, key) == 3) {
          const char *err = otaBegin(OTA_BLE, a, md5, key);
          if (err) {
            reply("ERR %s", err);
          } else {
            // fenêtre = octets que l'app envoie avant d'attendre un ACK ; elle tient dans la file
            size_t chunk = min(bleMtu() - 3, BLE_MAX_VALUE);
            otaWindow = min((size_t)OTA_WINDOW_MAX, (APP_QUEUE_LEN - 4) * chunk);
            otaAcked = 0;
            dataPeriod = 0;
            bleFast(true);
            reply("OTA_OK %u", (unsigned)otaWindow);
          }
        } else if (strcmp(cmd, "OTA_END") == 0) {
          const char *err = otaEnd(OTA_BLE);
          if (err) {
            otaFailed(err);
          } else {
            reply("OTA_DONE");
            restart = true;
          }
        } else if (strcmp(cmd, "OTA_ABORT") == 0) {
          otaAbort(OTA_BLE, "annulee par l'app");
          bleFast(false);
          reply("OK");
        } else if (sscanf(cmd, "DATA %lu %lu", &a, &b) == 2) {
          dataPeriod = a ? 1000 / min(a, 100UL) : 0;
          dataSize = constrain(b, 12UL, (unsigned long)min(bleMtu() - 3, BLE_MAX_VALUE));
          dataSeq = 0;
          dataNext = millis();
          reply("OK DATA %lu %u", a, dataSize);
        } else if (sscanf(cmd, "PING %lu", &a) == 1) {
          reply("PONG %lu", a);
        } else if (strcmp(cmd, "WIFI_ON") == 0) {
          xTaskNotify(g_wifiTask, WIFI_CMD_OPEN, eSetValueWithOverwrite);   // la tâche wifi répond
        } else if (strcmp(cmd, "WIFI_OFF") == 0) {
          xTaskNotify(g_wifiTask, WIFI_CMD_CLOSE, eSetValueWithOverwrite);
          reply("OK");
        } else if (strcmp(cmd, "REBOOT") == 0) {
          reply("OK");
          restart = true;
        } else {
          reply("ERR commande inconnue");
        }
      } else if (m.type == MSG_OTA_DATA && g_ota.source == OTA_BLE) {   // après un échec : la suite est ignorée
        const char *err = otaWrite(OTA_BLE, m.data, m.len);
        if (err) {
          otaFailed(err);
        } else if (g_ota.received - otaAcked >= otaWindow || g_ota.received == g_ota.size) {
          otaAcked = g_ota.received;
          reply("ACK %u", (unsigned)otaAcked);
        }
      } else if (m.type == MSG_OVERFLOW && g_ota.source == OTA_BLE) {
        otaFailed("file pleine (fenetre non respectee)");
      } else if (m.type == MSG_READY && g_otaPending) {
        // l'app a pu se reconnecter au nouveau firmware : il est bon
        esp_ota_mark_app_valid_cancel_rollback();
        g_otaPending = false;
        Serial.println("[OTA] Nouveau firmware valide definitivement");
      } else if (m.type == MSG_DISCONNECTED) {
        dataPeriod = 0;
        otaAbort(OTA_BLE, "liaison Bluetooth perdue");
      }
    }

    uint32_t now = millis();
    if (dataPeriod && (int32_t)(now - dataNext) >= 0) {
      // paquet DATA : u32 numéro, u32 temps ms, u32 RAM libre, puis bourrage
      uint8_t pkt[BLE_MAX_VALUE];
      uint32_t heap = ESP.getFreeHeap();
      memcpy(pkt, &dataSeq, 4);
      memcpy(pkt + 4, &now, 4);
      memcpy(pkt + 8, &heap, 4);
      memset(pkt + 12, 0x55, dataSize - 12);
      if (bleNotify(BLE_DATA, pkt, dataSize)) dataSeq++;
      dataNext += dataPeriod;
      if ((int32_t)(now - dataNext) > (int32_t)(10 * dataPeriod)) dataNext = now;   // trop en retard : on recale
    }
    if (g_ota.source == OTA_BLE && now - g_ota.lastData > OTA_IDLE_MS) otaFailed("plus de donnees recues");
    if (g_otaPending && now > OTA_VALIDATE_MS) {
      Serial.println("[OTA] L'app ne s'est pas reconnectee : retour a l'ancien firmware");
      restart = true;
    }
    if (restart) {
      vTaskDelay(pdMS_TO_TICKS(800));   // laisse partir la dernière notification
      ESP.restart();
    }
  }
}

void setup() {
  setCpuFrequencyMhz(CPU_MHZ);
  Serial.begin(115200);

  // État de démarrage : compteur, dernier résultat de mise à jour, firmware à valider ?
  Preferences p;
  p.begin("banc", false);
  g_boots = p.getUInt("boots", 0) + 1;
  p.putUInt("boots", g_boots);
  p.getString("ota", g_otaLast, sizeof g_otaLast);
  p.end();
  esp_ota_img_states_t st;
  g_otaPending = esp_ota_get_state_partition(esp_ota_get_running_partition(), &st) == ESP_OK &&
                 st == ESP_OTA_IMG_PENDING_VERIFY;
  Serial.printf("\n[BANC] Firmware %s sur %s, demarrage %lu%s\n", FW_VERSION, CONFIG_IDF_TARGET,
                (unsigned long)g_boots, g_otaPending ? ", a valider par l'app" : "");

  g_appQueue = xQueueCreate(APP_QUEUE_LEN, sizeof(Msg));
  xTaskCreate(wifiTask, "wifi", WIFI_TASK_STACK, nullptr, WIFI_TASK_PRIO, &g_wifiTask);
  bleStart();
  xTaskCreate(appTask, "app", APP_TASK_STACK, nullptr, APP_TASK_PRIO, nullptr);
}

void loop() {
  vTaskDelete(nullptr);   // tout tourne dans les tâches
}

#else   // ---------------------------------------------------------------- FIRMWARE_PIEGE

// Firmware volontairement cassé : il démarre mais n'ouvre pas le Bluetooth, l'app ne peut donc
// jamais le valider. Il redémarre au bout de 30 s et le chargeur doit remettre l'ancien firmware.
void setup() {
  Serial.begin(115200);
  Serial.println("\n[PIEGE] Firmware piege : pas de Bluetooth, retour a l'ancien firmware dans 30 s");
}

void loop() {
  delay(30000);
  esp_ota_img_states_t st;
  if (esp_ota_get_state_partition(esp_ota_get_running_partition(), &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
    Serial.println("[PIEGE] Redemarrage");
    delay(100);
    ESP.restart();
  }
  Serial.println("[PIEGE] Ce firmware piege n'est pas en attente de validation : rien a faire");
}

#endif
