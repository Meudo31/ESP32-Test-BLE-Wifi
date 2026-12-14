// ota.h — mise à jour du firmware, commune au Bluetooth et au Wi-Fi.
// Les fonctions renvoient nullptr si tout va bien, sinon la raison de l'échec (la mise à jour est alors annulée).
#pragma once
#include <stddef.h>
#include <stdint.h>

enum OtaSource : uint8_t { OTA_NONE, OTA_BLE, OTA_WIFI };

struct OtaState {
  volatile OtaSource source;   // liaison qui envoie le firmware en cours
  size_t size, received;
  uint32_t start, lastData;    // millis()
};

extern OtaState g_ota;
extern bool g_otaPending;      // ce firmware vient d'être installé et attend que l'app s'y connecte
extern char g_otaLast[80];     // résultat de la dernière mise à jour (affiché par l'app)

const char *otaBegin(OtaSource src, size_t size, const char *md5, const char *key);
const char *otaWrite(OtaSource src, const uint8_t *data, size_t len);
const char *otaEnd(OtaSource src);
void otaAbort(OtaSource src, const char *why);
