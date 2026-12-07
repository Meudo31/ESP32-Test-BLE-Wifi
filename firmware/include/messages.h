// messages.h — file unique vers la tâche principale. Commandes et morceaux de firmware
// passent par la même file : l'ordre d'arrivée est donc garanti (le dernier morceau
// est toujours traité avant OTA_END).
#pragma once
#include <stdint.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include "protocol.h"

enum MsgType : uint8_t {
  MSG_CTRL,          // commande texte reçue sur CTRL
  MSG_OTA_DATA,      // morceau de firmware reçu sur OTA_DATA
  MSG_CONNECTED,     // un téléphone s'est connecté
  MSG_READY,         // le téléphone s'est abonné à CTRL : liaison complète
  MSG_DISCONNECTED,  // le téléphone est parti
};

struct Msg {
  MsgType type;
  uint16_t len;
  uint8_t data[BLE_MAX_VALUE];
};

extern QueueHandle_t g_appQueue;
