// ble.h — serveur Bluetooth LE. Ses callbacks ne font que copier dans g_appQueue :
// tout le travail est fait par la tâche app.
#pragma once
#include <stddef.h>
#include <stdint.h>

enum BleChar : uint8_t { BLE_CTRL, BLE_DATA };

extern volatile uint16_t g_bleConn;   // liaison en cours, BLE_HS_CONN_HANDLE_NONE si aucune
extern char g_bleName[24];            // « BancTest-XXXX »

void bleStart();                                          // une fois, au démarrage
bool bleNotify(BleChar ch, const void *data, size_t len); // false si pas envoyé
void bleFast(bool fast);                                  // intervalle de connexion court (mise à jour)
uint16_t bleMtu();
