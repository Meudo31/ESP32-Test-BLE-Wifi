// ota.cpp — écriture d'un nouveau firmware dans la partition libre.
// Avant d'écrire : clé, taille, en-tête d'image ESP32 et puce visée. À la fin, Update.end(true)
// vérifie le MD5 avant de changer la partition de démarrage. Un mutex protège l'ensemble :
// la tâche app (Bluetooth) et la tâche wifi peuvent l'appeler.
#include "ota.h"

#include <Arduino.h>
#include <Preferences.h>
#include <Update.h>
#include <esp_app_format.h>
#include <esp_ota_ops.h>
#include <freertos/semphr.h>

#include "config.h"

OtaState g_ota = {OTA_NONE, 0, 0, 0, 0};
bool g_otaPending = false;
char g_otaLast[80] = "";

static SemaphoreHandle_t s_lock = xSemaphoreCreateMutex();

// Annule et note la raison. Appelée avec le mutex pris.
static const char *fail(const char *why) {
  if (Update.isRunning()) Update.abort();
  if (g_ota.source != OTA_NONE) {
    snprintf(g_otaLast, sizeof g_otaLast, "%s ECHEC %s", g_ota.source == OTA_BLE ? "ble" : "wifi", why);
    Serial.printf("[OTA] Echec : %s\n", why);
  }
  g_ota.source = OTA_NONE;
  return why;
}

const char *otaBegin(OtaSource src, size_t size, const char *md5, const char *key) {
  xSemaphoreTake(s_lock, portMAX_DELAY);
  const char *err = nullptr;
  const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
  if (strcmp(key, OTA_KEY) != 0) err = "cle invalide";
  else if (g_ota.source != OTA_NONE && g_ota.source != src) err = "mise a jour deja en cours par l'autre liaison";
  else if (strlen(md5) != 32) err = "md5 invalide";
  else if (!next || size < sizeof(esp_image_header_t) || size > next->size) err = "taille invalide";
  else {
    if (g_ota.source != OTA_NONE) fail("relancee");
    if (!Update.begin(size, U_FLASH) || !Update.setMD5(md5)) {
      err = fail(Update.errorString());
    } else {
      g_ota = {src, size, 0, millis(), millis()};
      Serial.printf("[OTA] Debut : %u octets par %s\n", (unsigned)size, src == OTA_BLE ? "Bluetooth" : "Wi-Fi");
    }
  }
  xSemaphoreGive(s_lock);
  return err;
}

const char *otaWrite(OtaSource src, const uint8_t *data, size_t len) {
  xSemaphoreTake(s_lock, portMAX_DELAY);
  const char *err = nullptr;
  const esp_image_header_t *h = (const esp_image_header_t *)data;
  if (g_ota.source != src) err = "aucune mise a jour en cours";
  else if (g_ota.received + len > g_ota.size) err = fail("plus de donnees que prevu");
  else if (g_ota.received == 0 && len < sizeof(esp_image_header_t)) err = fail("premier bloc trop court");
  else if (g_ota.received == 0 && h->magic != ESP_IMAGE_HEADER_MAGIC) err = fail("ce n'est pas un firmware ESP32");
  else if (g_ota.received == 0 && h->chip_id != CONFIG_IDF_FIRMWARE_CHIP_ID) err = fail("firmware pour une autre puce");
  else if (Update.write((uint8_t *)data, len) != len) err = fail(Update.errorString());
  else {
    g_ota.received += len;
    g_ota.lastData = millis();
  }
  xSemaphoreGive(s_lock);
  return err;
}

const char *otaEnd(OtaSource src) {
  xSemaphoreTake(s_lock, portMAX_DELAY);
  const char *err = nullptr;
  if (g_ota.source != src) err = "aucune mise a jour en cours";
  else if (g_ota.received != g_ota.size) err = fail("fichier incomplet");
  else if (!Update.end(true)) err = fail(Update.errorString());   // vérifie le MD5
  else {
    // gardé en mémoire : l'app le lit après le redémarrage
    snprintf(g_otaLast, sizeof g_otaLast, "%s OK %lu ms", src == OTA_BLE ? "ble" : "wifi",
             (unsigned long)(millis() - g_ota.start));
    Preferences p;
    p.begin("banc", false);
    p.putString("ota", g_otaLast);
    p.end();
    g_ota.source = OTA_NONE;
    Serial.println("[OTA] Firmware verifie et installe");
  }
  xSemaphoreGive(s_lock);
  return err;
}

void otaAbort(OtaSource src, const char *why) {
  xSemaphoreTake(s_lock, portMAX_DELAY);
  if (g_ota.source == src) fail(why);
  xSemaphoreGive(s_lock);
}
