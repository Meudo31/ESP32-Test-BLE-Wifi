# Protocole

## Bluetooth LE

Annonce : UUID du service ; nom `BancTest-XXXX` dans la réponse au scan.
Service `b5a10001-7c1e-4f3b-a8d2-6e9b3c5f0e01`, caractéristiques `b5a1000N-…` :

| N | Nom | Propriétés | Contenu |
|---|---|---|---|
| 2 | CTRL | write, notify | commandes texte, réponses et événements |
| 3 | OTA_DATA | write sans réponse | morceaux de firmware, `min(MTU-3, 512)` octets |
| 4 | DATA | notify | `u32 numéro, u32 temps ms, u32 RAM libre` + bourrage |
| 5 | INFO | read | JSON d'état (≤ 512 octets) |

L'app s'abonne à DATA puis à CTRL. L'abonnement à CTRL signale à l'ESP32 que la liaison est
complète : c'est ce qui valide un firmware fraîchement installé.

### Commandes (CTRL)

| Commande | Réponse |
|---|---|
| `OTA <taille> <md5> <clé>` | `OTA_OK <fenêtre>` ou `ERR …` |
| morceaux sur OTA_DATA | `ACK <octets reçus>` toutes les `<fenêtre>` octets et à la fin |
| `OTA_END` | `OTA_DONE` (redémarrage 0,8 s après) ou `ERR …` |
| `OTA_ABORT` | `OK` |
| `DATA <hz> <taille>` | `OK DATA …` (0 = arrêt, 100 Hz max) |
| `PING <n>` | `PONG <n>` |
| `WIFI_ON` | `WIFI <ssid> <mot de passe> <port>` (envoyé par la tâche wifi une fois le point d'accès ouvert) ou `ERR …` |
| `WIFI_OFF` | `OK` ; plus tard l'événement `WIFI_CLOSED` |
| `REBOOT` | `OK` |

Contrôle de flux de la mise à jour : l'app envoie sans réponse tant que `envoyé - acquitté < fenêtre`,
puis attend l'`ACK`. La fenêtre tient dans la file de l'ESP32 : rien ne peut déborder.

### INFO (JSON)

`n` nom, `fw` version, `chip` puce, `part` partition en cours, `val` 1 si le firmware attend sa
validation, `rbp` partition rejetée par un retour arrière, `boots` démarrages, `rst` cause du dernier
démarrage, `up` secondes depuis le démarrage, `heap`/`hmin` RAM libre / minimum atteint,
`st_app`/`st_wifi`/`st_ble` pile restante des tâches (octets), `conn`/`disc` connexions / coupures,
`why` 4 dernières raisons de coupure, `mtu`, `itv` intervalle de connexion (ms), `rssi`, `wifi` 1 si
le point d'accès est ouvert, `ota` résultat de la dernière mise à jour.

## Wi-Fi

Point d'accès `BancTest-XXXX` (WPA2, mot de passe fixe par carte, envoyé par Bluetooth), serveur
TCP sur `192.168.4.1:3333`, une ligne de commande puis des données brutes :

| Commande | Échange |
|---|---|
| `OTA <taille> <md5> <clé>` | `OK`, firmware brut, `DONE` (redémarrage) ou `ERR …` |
| `DOWN <octets>` | `OK`, puis les octets (générateur xorshift32, graine `0x2545F491`) |
| `UP <octets>` | `OK`, l'app envoie les octets (même générateur), `DONE` ou `ERR …` |
| `QUIT` | fin |
