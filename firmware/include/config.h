// config.h — tous les réglages du firmware de test.
#pragma once

#define FW_VERSION "1.0.3"

// ---------------------------------------------------------------- Bluetooth
// Nom annoncé : BLE_NAME_PREFIX + 4 chiffres hexa de l'adresse (ex. « BancTest-1A2B »),
// pour distinguer plusieurs cartes.
#define BLE_NAME_PREFIX "BancTest-"
// Intervalle d'annonce : plus long = moins de courant, découverte un peu plus lente.
#define BLE_ADV_INTERVAL_MS 250
// Puissance d'émission Bluetooth (dBm). Plus bas = moins de courant. Sur les ESP32-C3 Super Mini,
// une puissance élevée empêche souvent la radio d'émettre (défaut connu de ces cartes).
#define BLE_TX_POWER_DBM 3
// Intervalle de connexion normal (unités de 1,25 ms) : 30-50 ms laisse du temps radio
// aux autres appareils Bluetooth du téléphone.
#define BLE_CONN_MIN 24
#define BLE_CONN_MAX 40
// Pendant une mise à jour : 7,5-15 ms pour aller plus vite.
#define BLE_CONN_FAST_MIN 6
#define BLE_CONN_FAST_MAX 12
// Coupure si plus rien n'est reçu pendant 4 s (unités de 10 ms).
#define BLE_SUPERVISION_TIMEOUT 400

// ---------------------------------------------------------------- mise à jour
// Clé demandée pour toute mise à jour (BLE et Wi-Fi). Identique dans l'app (Proto.java).
#define OTA_KEY "banc-test-ota"
// Octets reçus entre deux accusés de réception (BLE). Limité aussi par la file d'attente.
#define OTA_WINDOW_MAX 4096
// Abandon si aucune donnée pendant ce délai.
#define OTA_IDLE_TIMEOUT_MS 15000
// Après une mise à jour, le nouveau firmware doit voir l'app se connecter dans ce délai,
// sinon l'ESP32 redémarre et revient à l'ancien firmware.
#define OTA_VALIDATE_TIMEOUT_MS 120000

// ---------------------------------------------------------------- Wi-Fi (point d'accès temporaire)
#define WIFI_PORT 3333
// Puissance Wi-Fi réduite : même défaut des C3 Super Mini (Wi-Fi muet à pleine puissance).
#define WIFI_TX_POWER WIFI_POWER_8_5dBm
#define WIFI_CHANNEL 6
// Le point d'accès se ferme après ce délai sans activité.
#define WIFI_IDLE_TIMEOUT_MS 120000

// ---------------------------------------------------------------- système
#define CPU_MHZ 160
// Rappel périodique de l'état Bluetooth sur le port série (0 = jamais)
#define STATUS_PRINT_MS 5000
// Tâches : pile (octets), priorité
#define APP_TASK_STACK 6144
#define APP_TASK_PRIO 3
#define WIFI_TASK_STACK 6144
#define WIFI_TASK_PRIO 2
// File de messages BLE -> tâche principale (chaque message fait ~520 octets)
#define APP_QUEUE_LEN 16
