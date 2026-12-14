// app.h — ce que les tâches partagent avec la tâche app (main.cpp).
// Une seule file : commandes et morceaux de firmware y passent dans l'ordre d'arrivée,
// donc le dernier morceau est toujours traité avant OTA_END.
#pragma once
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>

#include "config.h"

enum MsgType : uint8_t {
  MSG_CTRL,          // commande texte reçue sur CTRL
  MSG_OTA_DATA,      // morceau de firmware reçu sur OTA_DATA
  MSG_OVERFLOW,      // la file était pleine : un morceau de firmware a été perdu
  MSG_READY,         // l'app s'est abonnée à CTRL : liaison complète
  MSG_DISCONNECTED,  // le téléphone est parti
};

struct Msg {
  MsgType type;
  uint16_t len;
  uint8_t data[BLE_MAX_VALUE];
};

extern QueueHandle_t g_appQueue;
extern uint32_t g_boots;   // nombre de démarrages (gardé en mémoire flash)
