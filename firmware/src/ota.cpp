// ota.cpp — mise à jour du firmware (commune BLE / Wi-Fi).
// Vérifications avant d'écrire quoi que ce soit : clé, taille, image ESP32, bonne puce.
// Update.end(true) vérifie le MD5 avant de changer la partition de démarrage.
#include "ota.h"

#include <Arduino.h>
#include <Update.h>
#include <esp_app_format.h>
#include <esp_ota_ops.h>
#include <freertos/semphr.h>
#include <string.h>

#include "config.h"

static SemaphoreHandle_t s_lock;
static OtaSource s_src = OTA_NONE;
static size_t s_expected = 0, s_received = 0;
static uint32_t s_lastData = 0;
static bool s_pendingValidation = false;

struct Lock {
  Lock() { xSemaphoreTake(s_lock, portMAX_DELAY); }
  ~Lock() { xSemaphoreGive(s_lock); }
};

static const char *failLocked(const char *why) {
  if (Update.isRunning()) Update.abort();
  if (s_src != OTA_NONE) Serial.printf("[OTA] Echec : %s\n", why);
  s_src = OTA_NONE;
  return why;
}

void otaInit() {
  s_lock = xSemaphoreCreateMutex();
  const esp_partition_t *running = esp_ota_get_running_partition();
  esp_ota_img_states_t st;
  if (esp_ota_get_state_partition(running, &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
    s_pendingValidation = true;
    Serial.println("[OTA] Nouveau firmware a valider (connexion de l'app attendue)");
  }
}

const char *otaBegin(OtaSource src, size_t size, const char *md5, const char *key) {
  Lock l;
  if (strcmp(key ? key : "", OTA_KEY) != 0) return "cle invalide";
  if (s_src != OTA_NONE && s_src != src) return "mise a jour deja en cours par l'autre liaison";
  if (s_src != OTA_NONE) failLocked("relance");
  if (!md5 || strlen(md5) != 32) return "md5 invalide";
  const esp_partition_t *next = esp_ota_get_next_update_partition(nullptr);
  if (!next) return "pas de partition de mise a jour";
  if (size < sizeof(esp_image_header_t) || size > next->size) return "taille invalide";
  if (!Update.begin(size, U_FLASH)) return failLocked(Update.errorString());
  if (!Update.setMD5(md5)) return failLocked("md5 invalide");
  s_src = src;
  s_expected = size;
  s_received = 0;
  s_lastData = millis();
  Serial.printf("[OTA] Debut : %u octets par %s\n", (unsigned)size, src == OTA_BLE ? "BLE" : "Wi-Fi");
  return nullptr;
}

const char *otaWrite(OtaSource src, const uint8_t *data, size_t len) {
  Lock l;
  if (s_src != src) return "aucune mise a jour en cours";
  if (s_received + len > s_expected) return failLocked("plus de donnees que prevu");
  if (s_received == 0) {
    // en-tête d'image : octet magique et puce visée
    if (len < sizeof(esp_image_header_t)) return failLocked("premier bloc trop court");
    const esp_image_header_t *h = (const esp_image_header_t *)data;
    if (h->magic != ESP_IMAGE_HEADER_MAGIC) return failLocked("ce n'est pas un firmware ESP32");
    if (h->chip_id != CONFIG_IDF_FIRMWARE_CHIP_ID) return failLocked("firmware pour une autre puce");
  }
  if (Update.write((uint8_t *)data, len) != len) return failLocked(Update.errorString());
  s_received += len;
  s_lastData = millis();
  return nullptr;
}

const char *otaEnd(OtaSource src) {
  Lock l;
  if (s_src != src) return "aucune mise a jour en cours";
  if (s_received != s_expected) return failLocked("fichier incomplet");
  if (!Update.end(true)) return failLocked(Update.errorString());   // vérifie le MD5
  s_src = OTA_NONE;
  Serial.println("[OTA] Firmware verifie et installe");
  return nullptr;
}

void otaAbort(OtaSource src, const char *why) {
  Lock l;
  if (s_src == src) failLocked(why);
}

OtaSource otaActive() { return s_src; }
size_t otaReceived() { return s_received; }
size_t otaExpected() { return s_expected; }
uint32_t otaIdleMs() { return s_src == OTA_NONE ? 0 : millis() - s_lastData; }

bool otaPendingValidation() { return s_pendingValidation; }

void otaMarkValid() {
  if (!s_pendingValidation) return;
  esp_ota_mark_app_valid_cancel_rollback();
  s_pendingValidation = false;
  Serial.println("[OTA] Firmware valide definitivement");
}
