// ble_link.h — serveur Bluetooth LE (NimBLE). Les callbacks ne font que copier
// dans la file g_appQueue : aucun travail long dans la pile Bluetooth.
#pragma once
#include <stddef.h>
#include <stdint.h>

void bleStart();
bool bleConnected();
uint16_t bleMtu();
// Réponse ou événement texte vers le téléphone (CTRL).
void bleNotifyCtrl(const char *text);
// Paquet de mesures (DATA). Renvoie false si la pile Bluetooth l'a refusé.
bool bleNotifyData(const uint8_t *data, size_t len);
// Intervalle de connexion court (mise à jour) ou normal.
void bleFastConnection(bool fast);
const char *bleName();
// Affiche sur le port série le nom, l'adresse, la puissance et l'état (annonce / connecté).
void blePrintStatus();
