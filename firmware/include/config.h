// config.h — réglages du firmware et contrat avec l'app (voir docs/protocole.md).
#pragma once

#define FW_VERSION "2.0.0"

// ---------------------------------------------------------------- contrat avec l'app (Ble.java, Tests.java)
#define UUID_SERVICE  "b5a10001-7c1e-4f3b-a8d2-6e9b3c5f0e01"
#define UUID_CTRL     "b5a10002-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // write + notify : commandes et réponses texte
#define UUID_OTA_DATA "b5a10003-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // write sans réponse : morceaux de firmware
#define UUID_DATA     "b5a10004-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // notify : flux de test
#define UUID_INFO     "b5a10005-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // read : état en JSON
#define NAME_PREFIX   "BancTest-"                             // + 4 chiffres hexa de l'adresse
#define OTA_KEY       "banc-test-ota"                         // demandée pour toute mise à jour
#define WIFI_PORT     3333
#define TEST_SEED     0x2545F491                              // générateur des données Wi-Fi (xorshift32)
#define BLE_MAX_VALUE 512                                     // taille maximale d'une valeur BLE

// ---------------------------------------------------------------- Bluetooth
#define BLE_TX_POWER_DBM 3          // bas : moins de courant, et les C3 Super Mini saturent à pleine puissance
#define BLE_ADV_INTERVAL_MS 250     // annonce : plus long = moins de courant
#define BLE_CONN_MIN 24             // intervalle normal 30-50 ms (unités de 1,25 ms) : ménage le téléphone
#define BLE_CONN_MAX 40
#define BLE_FAST_MIN 6              // pendant une mise à jour : 7,5-15 ms
#define BLE_FAST_MAX 12
#define BLE_TIMEOUT 400             // coupure après 4 s sans nouvelles (unités de 10 ms)

// ---------------------------------------------------------------- mise à jour
#define OTA_WINDOW_MAX 4096         // octets BLE entre deux accusés de réception
#define OTA_IDLE_MS 15000           // abandon si plus rien n'arrive
#define OTA_VALIDATE_MS 120000      // un nouveau firmware non validé par l'app est abandonné après ce délai

// ---------------------------------------------------------------- Wi-Fi (point d'accès temporaire)
#define WIFI_TX_POWER WIFI_POWER_8_5dBm
#define WIFI_CHANNEL 6
#define WIFI_IDLE_MS 120000         // fermeture après ce délai sans activité
#define WIFI_STALL_MS 10000         // abandon d'un envoi ou d'une réception bloqués

// ---------------------------------------------------------------- FreeRTOS
#define APP_QUEUE_LEN 16            // messages de la pile Bluetooth vers la tâche app (~520 octets chacun)
#define APP_TASK_STACK 6144
#define APP_TASK_PRIO 3
#define WIFI_TASK_STACK 6144
#define WIFI_TASK_PRIO 2
#define CPU_MHZ 160
