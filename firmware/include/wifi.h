// wifi.h — point d'accès temporaire et serveur TCP de test (tâche wifi).
// La tâche app la commande par notification FreeRTOS : xTaskNotify(g_wifiTask, WIFI_CMD_OPEN, ...).
// La tâche wifi répond elle-même sur CTRL : « WIFI <ssid> <mot de passe> <port> » ou « ERR … »,
// et « WIFI_CLOSED » quand elle referme.
#pragma once
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

enum WifiCmd : uint32_t { WIFI_CMD_OPEN = 1, WIFI_CMD_CLOSE = 2 };

extern TaskHandle_t g_wifiTask;
extern volatile bool g_wifiOpen;

void wifiTask(void *);
