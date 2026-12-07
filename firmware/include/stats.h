// stats.h — compteurs et mesures exposés au téléphone (caractéristique INFO, JSON).
#pragma once
#include <stddef.h>
#include <stdint.h>

void statsInit();
void statsConnected();
void statsDisconnected(int reason);
void statsNotifyFailed();
void statsDataSent();
void statsOtaResult(const char *src, bool ok, uint32_t ms, const char *err);
void statsSetLink(uint16_t mtu, uint16_t intervalUnits, int8_t rssi);
// Écrit le JSON dans out ; renvoie sa longueur.
size_t statsJson(char *out, size_t max);
