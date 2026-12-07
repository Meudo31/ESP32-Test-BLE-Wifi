// protocol.h — contrat Bluetooth entre le firmware et l'app (identique à Proto.java).
// Voir docs/protocole.md.
#pragma once

// Un service, 4 caractéristiques. UUID propres à ce banc de test.
#define UUID_SERVICE  "b5a10001-7c1e-4f3b-a8d2-6e9b3c5f0e01"
#define UUID_CTRL     "b5a10002-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // write + notify : commandes texte et réponses
#define UUID_OTA_DATA "b5a10003-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // write sans réponse : morceaux de firmware
#define UUID_DATA     "b5a10004-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // notify : flux de mesures de test
#define UUID_INFO     "b5a10005-7c1e-4f3b-a8d2-6e9b3c5f0e01"  // read : JSON d'état et de statistiques

// Paquet DATA (little-endian) : u32 numéro, u32 temps ms, u32 RAM libre, puis bourrage.
#define DATA_HEADER_SIZE 12

// Taille maximale d'une valeur d'attribut BLE.
#define BLE_MAX_VALUE 512
