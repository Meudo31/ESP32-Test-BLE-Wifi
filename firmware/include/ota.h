// ota.h — mise à jour du firmware, commune au BLE et au Wi-Fi (protégée par un mutex).
// En cas d'échec, rien n'est changé : l'ancien firmware reste celui qui démarre.
#pragma once
#include <stddef.h>
#include <stdint.h>

enum OtaSource : uint8_t { OTA_NONE, OTA_BLE, OTA_WIFI };

void otaInit();
// Chaque fonction renvoie nullptr si tout va bien, sinon la raison de l'échec.
const char *otaBegin(OtaSource src, size_t size, const char *md5, const char *key);
const char *otaWrite(OtaSource src, const uint8_t *data, size_t len);
const char *otaEnd(OtaSource src);
void otaAbort(OtaSource src, const char *why);

OtaSource otaActive();
size_t otaReceived();
size_t otaExpected();
// Millisecondes depuis la dernière donnée reçue (0 si aucune mise à jour).
uint32_t otaIdleMs();

// Validation du firmware qui vient d'être installé (retour arrière sinon).
bool otaPendingValidation();
void otaMarkValid();
