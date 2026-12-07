// wifi_link.h — point d'accès Wi-Fi temporaire, ouvert à la demande du téléphone (via BLE).
// Sert à la mise à jour rapide et aux tests de transfert. Fermé après WIFI_IDLE_TIMEOUT_MS.
#pragma once
#include <stddef.h>

void wifiInit();
// Ouvre le point d'accès ; remplit ssid/pass. Renvoie nullptr ou la raison de l'échec.
const char *wifiOpen(char *ssid, size_t ssidLen, char *pass, size_t passLen);
void wifiClose();
bool wifiIsOpen();
