// stats.cpp — mesures exposées au téléphone (lecture de INFO).
#include "stats.h"

#include <Arduino.h>
#include <Preferences.h>
#include <esp_ota_ops.h>
#include <freertos/task.h>

#include "ble_link.h"
#include "config.h"
#include "ota.h"
#include "wifi_link.h"

static uint32_t s_boots = 0;
static uint32_t s_connections = 0, s_disconnections = 0, s_notifyFailed = 0, s_dataSent = 0;
static int s_lastReasons[4] = {0, 0, 0, 0};
static uint16_t s_mtu = 0, s_interval = 0;
static int8_t s_rssi = 0;
static char s_lastOta[72] = "";
static char s_rollback[20] = "";

void statsInit() {
  Preferences p;
  p.begin("banc", false);
  s_boots = p.getUInt("boots", 0) + 1;
  p.putUInt("boots", s_boots);
  p.getString("ota", s_lastOta, sizeof s_lastOta);
  p.end();
  const esp_partition_t *bad = esp_ota_get_last_invalid_partition();
  if (bad) snprintf(s_rollback, sizeof s_rollback, "%s", bad->label);
}

void statsConnected() { s_connections++; }

void statsDisconnected(int reason) {
  s_disconnections++;
  memmove(&s_lastReasons[1], &s_lastReasons[0], 3 * sizeof(int));
  s_lastReasons[0] = reason;
}

void statsNotifyFailed() { s_notifyFailed++; }
void statsDataSent() { s_dataSent++; }

void statsOtaResult(const char *src, bool ok, uint32_t ms, const char *err) {
  snprintf(s_lastOta, sizeof s_lastOta, "%s %s %lu ms%s%s", src, ok ? "OK" : "ECHEC", (unsigned long)ms,
           err ? " " : "", err ? err : "");
  if (ok) {   // gardé en mémoire pour l'afficher après le redémarrage
    Preferences p;
    p.begin("banc", false);
    p.putString("ota", s_lastOta);
    p.end();
  }
}

void statsSetLink(uint16_t mtu, uint16_t intervalUnits, int8_t rssi) {
  s_mtu = mtu;
  s_interval = intervalUnits;
  s_rssi = rssi;
}

static unsigned stackLeft(const char *task) {
  TaskHandle_t h = xTaskGetHandle(task);
  return h ? (unsigned)uxTaskGetStackHighWaterMark(h) : 0;
}

static const char *resetReason() {
  switch (esp_reset_reason()) {
    case ESP_RST_POWERON: return "alimentation";
    case ESP_RST_SW: return "logiciel";
    case ESP_RST_PANIC: return "plantage";
    case ESP_RST_INT_WDT:
    case ESP_RST_TASK_WDT:
    case ESP_RST_WDT: return "chien de garde";
    case ESP_RST_BROWNOUT: return "tension trop basse";
    case ESP_RST_DEEPSLEEP: return "veille";
    case ESP_RST_USB: return "usb";
    default: return "autre";
  }
}

static size_t buildJson(char *out, size_t max, const char *lastOta) {
  const esp_partition_t *run = esp_ota_get_running_partition();
  const esp_app_desc_t *app = esp_app_get_description();
#ifdef CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE
  const int rb = 1;
#else
  const int rb = 0;
#endif
  // Clés courtes : la valeur d'un attribut BLE est limitée à 512 octets (voir docs/protocole.md).
  int n = snprintf(out, max,
      "{\"n\":\"%s\",\"fw\":\"%s\",\"b\":\"%s %s\",\"chip\":\"%s\",\"mhz\":%u,"
      "\"part\":\"%s\",\"val\":%d,\"rb\":%d,\"rbp\":\"%s\",\"boots\":%lu,\"rst\":\"%s\",\"up\":%lu,"
      "\"heap\":%u,\"hmin\":%u,\"hblk\":%u,\"st_app\":%u,\"st_wifi\":%u,\"st_ble\":%u,"
      "\"conn\":%lu,\"disc\":%lu,\"why\":[%d,%d,%d,%d],\"nf\":%lu,\"ds\":%lu,"
      "\"mtu\":%u,\"itv\":%.2f,\"rssi\":%d,\"wifi\":%d,\"size\":%u,\"slot\":%u,\"ota\":\"%s\"}",
      bleName(), FW_VERSION, app->date, app->time, CONFIG_IDF_TARGET, (unsigned)getCpuFrequencyMhz(),
      run ? run->label : "?", otaPendingValidation() ? 1 : 0, rb, s_rollback, (unsigned long)s_boots,
      resetReason(), (unsigned long)(millis() / 1000),
      (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getMinFreeHeap(), (unsigned)ESP.getMaxAllocHeap(),
      stackLeft("app"), stackLeft("wifi"), stackLeft("nimble_host"),
      (unsigned long)s_connections, (unsigned long)s_disconnections, s_lastReasons[0], s_lastReasons[1],
      s_lastReasons[2], s_lastReasons[3], (unsigned long)s_notifyFailed, (unsigned long)s_dataSent,
      s_mtu, s_interval * 1.25f, s_rssi, wifiIsOpen() ? 1 : 0,
      (unsigned)ESP.getSketchSize(), (unsigned)ESP.getFreeSketchSpace(), lastOta);
  return n < 0 || (size_t)n >= max ? 0 : (size_t)n;
}

size_t statsJson(char *out, size_t max) {
  size_t n = buildJson(out, max, s_lastOta);
  if (n == 0) n = buildJson(out, max, "");   // trop long : on retire le dernier résultat OTA
  return n;
}
