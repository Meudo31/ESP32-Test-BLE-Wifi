# Banc de test ESP32 : FOTA, Bluetooth LE et Wi-Fi

Un firmware et une app Android **volontairement simples**, qui mettent à rude épreuve :
- la mise à jour du firmware (FOTA) par **Bluetooth** et par **Wi-Fi** ;
- la connexion / reconnexion Bluetooth LE ;
- le transfert de données en Wi-Fi.

Ils servent à trouver la façon la plus robuste et la plus sobre de faire ces trois choses, sur
**n'importe quel ESP32** (ESP32, C3, S3, C6) et **n'importe quel téléphone Android** (8 et plus ;
10 et plus pour le Wi-Fi). Le plan de tests est dans [docs/plan_de_test.md](docs/plan_de_test.md),
le protocole dans [docs/protocole.md](docs/protocole.md).

## Installer

1. **Première fois seulement, par USB** : flasher `firmware-complet-<puce>.bin` à l'adresse `0x0`
   (avec [ESP Web Flasher](https://espressif.github.io/esptool-js/)), ou `pio run -d firmware -e esp32c3 -t upload`.
   Ensuite, tout se fait sans fil.
2. Installer `BancTest.apk`. Elle est signée avec une clé fixe : les versions suivantes
   s'installent par-dessus, sans désinstaller.

## Utiliser

1. **Chercher** : liste les cartes du banc (`BancTest-XXXX`, les 4 derniers chiffres de l'adresse).
2. **Connecter**, puis choisir un test, le nombre de répétitions, **Lancer**.
3. **Exporter** enregistre le journal CSV (un résultat par ligne) où vous voulez.

Gardez l'app au premier plan pendant un test : dès qu'elle passe en arrière-plan, elle coupe tout.

| Test | Ce qu'il vérifie |
|---|---|
| Connexions / déconnexions | connexion complète n fois, temps de connexion |
| Aller-retour de commandes | latence des commandes |
| Flux de données | 20 paquets/s pendant n minutes, paquets perdus, RAM |
| Mise à jour Bluetooth | n mises à jour de suite, redémarrage sur l'autre partition |
| Mise à jour Wi-Fi | idem par le point d'accès temporaire de l'ESP32 |
| Mise à jour coupée | coupure au hasard : l'ancien firmware doit rester |
| Fichiers invalides | clé, MD5, tronqué, pas une image, autre puce, trop gros : tout refusé |
| Transfert Wi-Fi | 1 Mo dans chaque sens, contenu vérifié, débit |
| Firmware piégé | un firmware sans Bluetooth doit être annulé tout seul (retour arrière) |

## Principes (leçons des projets précédents et des campagnes de test)

**Firmware : 3 tâches FreeRTOS**
- `nimble_host` (pile Bluetooth) : ses callbacks ne font que copier dans une file, sans attendre.
- `app` : traite la file (commandes, écriture du firmware reçu par Bluetooth, flux de test). Commandes et
  morceaux de firmware passent par la même file : l'ordre est garanti.
- `wifi` : endormie tant que le Wi-Fi est fermé, réveillée par notification FreeRTOS quand l'app le demande.
- Mise à jour : clé, taille, image ESP32 et **bonne puce** vérifiées avant d'écrire, MD5 vérifié à la fin.
- **Retour arrière** : un nouveau firmware n'est validé que quand l'app s'y reconnecte. Sinon, au
  bout de 2 minutes, l'ESP32 revient tout seul à l'ancien. Plus jamais de retour obligé à l'USB.
- Intervalle de connexion 30-50 ms (7,5-15 ms seulement pendant une mise à jour), annonce toutes les
  250 ms, puissance radio basse, Wi-Fi éteint sauf à la demande (fermé après 2 min d'inactivité).
- Wi-Fi : envoi direct sur le socket (la bibliothèque Arduino coupe la connexion quand lwIP manque de
  tampons), une nouvelle connexion remplace une ancienne restée muette, et l'ESP32 attend que le
  téléphone ait lu `DONE` avant de redémarrer.

**App**
- Aucune reconnexion automatique ni relance en boucle : essais bornés, délai qui double.
- Au plus 4 recherches Bluetooth par 30 s ; reconnexion directe par adresse, sans recherche.
- Une seule opération Bluetooth à la fois ; une réponse en retard ne peut pas être prise pour
  la suivante ; délai dépassé = liaison fermée.
- Wi-Fi : Android met tout l'envoi en tampon, donc la réponse finale est attendue selon la taille ;
  verrou Wi-Fi « faible latence » pendant les échanges seulement ; un VPN actif bloque tout (EPERM).
- Si la réponse Wi-Fi d'une mise à jour se perd, le Bluetooth vérifie après le redémarrage.
- Rien en arrière-plan : pas de service, pas de notification, pas de tâche planifiée.
- **Désinstallation propre** : sauvegarde Android désactivée, journal dans le stockage privé, Wi-Fi de
  l'ESP32 jamais enregistré dans les réseaux du téléphone, pas d'appairage Bluetooth.

**Code** : le plus court et le plus lisible possible. Pas de fonction utilitaire appelée une seule fois
(seules exceptions : les points d'entrée d'un module, comme `bleStart`, et les méthodes imposées par
Android ou FreeRTOS).

## Structure

```
firmware/                 PlatformIO (Arduino 3, NimBLE 2)
  include/config.h        réglages et contrat avec l'app (UUID, clé, port)
  include/app.h           file de messages vers la tâche app
  src/main.cpp            démarrage, tâche app (commandes, mise à jour Bluetooth, flux, validation)
  src/ble.cpp             serveur Bluetooth LE et état JSON (INFO)
  src/ota.cpp             mise à jour commune Bluetooth / Wi-Fi
  src/wifi.cpp            tâche wifi : point d'accès temporaire + serveur TCP
android/                  app Java, aucune dépendance
  MainActivity.java       écran unique, autorisations, export du journal
  Ble.java                client Bluetooth (API bloquante, un seul thread)
  WifiLink.java           Wi-Fi temporaire (WifiNetworkSpecifier)
  Tests.java              les scénarios et le journal CSV
.github/workflows/build.yml   4 puces × (normal + piégé), APK avec les firmwares embarqués
```
