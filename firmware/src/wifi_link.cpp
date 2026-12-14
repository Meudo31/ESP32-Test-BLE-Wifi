// wifi_link.cpp — point d'accès temporaire + serveur TCP brut (pas de HTTP : plus simple et plus léger).
//
// Le téléphone se connecte à 192.168.4.1:WIFI_PORT et envoie une ligne de commande :
//   OTA <taille> <md5> <clé>\n  -> "OK\n", puis le firmware brut -> "DONE\n" (redémarrage) ou "ERR …\n"
//   DOWN <octets>\n              -> "OK\n", puis <octets> pseudo-aléatoires (le téléphone vérifie)
//   UP <octets>\n                -> "OK\n", reçoit <octets> pseudo-aléatoires -> "DONE\n" ou "ERR …\n"
// Le contenu des tests DOWN/UP est généré par xorshift32 (graine fixe), comme dans l'app.
#include "wifi_link.h"

#include <Arduino.h>
#include <Preferences.h>
#include <WiFi.h>
#include <errno.h>
#include <lwip/sockets.h>
#include <esp_mac.h>
#include <esp_random.h>
#include <freertos/task.h>

#include "ble_link.h"
#include "config.h"
#include "ota.h"
#include "stats.h"

static TaskHandle_t s_task = nullptr;
static volatile bool s_open = false;
static volatile bool s_closeRequest = false;
static uint32_t s_lastActivity = 0;
static char s_ssid[33], s_pass[17];
static volatile bool s_restart = false;

static const size_t BUF_SIZE = 4096;

static uint32_t xorshift(uint32_t &s) {
  s ^= s << 13;
  s ^= s >> 17;
  s ^= s << 5;
  return s;
}

static void fill(uint8_t *buf, size_t n, uint32_t &seed) {
  for (size_t i = 0; i < n; i++) buf[i] = (uint8_t)xorshift(seed);
}

// Lit une ligne terminée par \n (sans le \n). false si délai dépassé ou ligne trop longue.
// n = caractères déjà reçus : un appel suivant reprend la ligne là où elle en était.
static bool readLine(WiFiClient &c, char *line, size_t max, uint32_t timeoutMs, size_t &n) {
  uint32_t t0 = millis();
  while (millis() - t0 < timeoutMs && c.connected() && !s_closeRequest) {
    int ch = c.read();
    if (ch < 0) {
      vTaskDelay(pdMS_TO_TICKS(5));
      continue;
    }
    if (ch == '\n') {
      line[n] = 0;
      n = 0;
      return true;
    }
    if (ch != '\r') {
      if (n + 1 >= max) {
        n = 0;
        return false;
      }
      line[n++] = (char)ch;
    }
  }
  return false;
}

// Lit exactement len octets (ou moins si la fin du transfert est atteinte).
static int readSome(WiFiClient &c, uint8_t *buf, size_t len, uint32_t timeoutMs) {
  size_t got = 0;
  uint32_t t0 = millis();
  while (got < len && millis() - t0 < timeoutMs && !s_closeRequest) {
    int a = c.available();
    if (a <= 0) {
      if (!c.connected()) break;
      vTaskDelay(pdMS_TO_TICKS(2));
      continue;
    }
    int r = c.read(buf + got, min((size_t)a, len - got));
    if (r > 0) {
      got += r;
      t0 = millis();
    }
  }
  return (int)got;
}

static void handleOta(WiFiClient &c, unsigned long size, const char *md5, const char *key, uint8_t *buf) {
  uint32_t t0 = millis();
  const char *err = otaBegin(OTA_WIFI, size, md5, key);
  if (err) {
    c.printf("ERR %s\n", err);
    return;
  }
  size_t w = c.print("OK\n");
  Serial.printf("[WIFI] OK envoye (%u octets), reception du firmware...\n", (unsigned)w);
  size_t left = size;
  while (left > 0) {
    int n = readSome(c, buf, min(left, BUF_SIZE), 10000);
    if (n <= 0) {
      Serial.printf("[WIFI] Plus rien recu apres %u / %lu octets\n", (unsigned)(size - left), size);
      otaAbort(OTA_WIFI, "transfert Wi-Fi interrompu");
      statsOtaResult("wifi", false, millis() - t0, "interrompu");
      return;
    }
    err = otaWrite(OTA_WIFI, buf, n);
    if (err) {
      c.printf("ERR %s\n", err);
      statsOtaResult("wifi", false, millis() - t0, err);
      return;
    }
    left -= n;
    s_lastActivity = millis();
  }
  err = otaEnd(OTA_WIFI);
  statsOtaResult("wifi", err == nullptr, millis() - t0, err);
  if (err) {
    c.printf("ERR %s\n", err);
    return;
  }
  c.print("DONE\n");
  c.flush();
  // Laisse le téléphone lire DONE et fermer lui-même avant le redémarrage (2 s au plus).
  uint32_t t1 = millis();
  while (c.connected() && millis() - t1 < 2000) vTaskDelay(pdMS_TO_TICKS(20));
  s_restart = true;
}

// Envoie len octets ; false si erreur réelle ou 10 s sans progrès (journal série avec errno).
static bool sendAll(WiFiClient &c, const uint8_t *buf, size_t len) {
  int fd = c.fd();
  if (fd < 0) return false;
  size_t done = 0;
  uint32_t t0 = millis();
  while (done < len && !s_closeRequest) {
    size_t part = min(len - done, (size_t)1460);   // un segment TCP : ménage la RAM de lwIP
    int r = send(fd, buf + done, part, MSG_DONTWAIT);
    if (r > 0) {
      done += r;
      t0 = millis();
      continue;
    }
    int e = errno;
    if (r < 0 && e != EAGAIN && e != EWOULDBLOCK && e != ENOMEM) {
      Serial.printf("[WIFI] Envoi impossible : errno %d (%s)\n", e, strerror(e));
      return false;
    }
    if (millis() - t0 > 10000) {
      Serial.printf("[WIFI] Envoi bloque 10 s (errno %d), RAM libre %u\n", e, (unsigned)ESP.getFreeHeap());
      return false;
    }
    vTaskDelay(pdMS_TO_TICKS(5));
  }
  return done == len;
}

static void handleDown(WiFiClient &c, unsigned long bytes, uint8_t *buf) {
  c.print("OK\n");
  uint32_t seed = 0x2545F491;
  while (bytes > 0 && c.connected()) {
    size_t n = min((size_t)bytes, BUF_SIZE);
    fill(buf, n, seed);
    // Envoi direct sur le socket : WiFiClient::write() ferme la connexion à la moindre erreur,
    // or lwIP répond souvent ENOMEM (tampons pleins) quand le téléphone lit moins vite.
    // On réessaie alors, et on n'abandonne qu'après 10 s sans aucun progrès.
    if (!sendAll(c, buf, n)) {
      Serial.printf("[WIFI] DOWN abandonne (%lu octets restants)\n", bytes);
      return;
    }
    bytes -= n;
    s_lastActivity = millis();
  }
}

static void handleUp(WiFiClient &c, unsigned long bytes, uint8_t *buf, uint8_t *ref) {
  c.print("OK\n");
  uint32_t seed = 0x2545F491;
  bool same = true;
  while (bytes > 0) {
    int n = readSome(c, buf, min((size_t)bytes, BUF_SIZE), 10000);
    if (n <= 0) return;   // téléphone parti
    fill(ref, n, seed);
    if (memcmp(buf, ref, n) != 0) same = false;
    bytes -= n;
    s_lastActivity = millis();
  }
  c.print(same ? "DONE\n" : "ERR donnees corrompues\n");
}

static void serveClient(WiFiServer &server, WiFiClient &c, uint8_t *buf, uint8_t *ref) {
  c.setNoDelay(true);
  char line[128];
  while (c.connected() && !s_closeRequest) {
    // Attente de commande par tranches courtes : si le téléphone ouvre une nouvelle connexion
    // (l'ancienne est morte sans prévenir), on abandonne l'ancienne au lieu de bloquer.
    bool got = false;
    size_t n0 = 0;
    for (int i = 0; i < 30 && !got && c.connected(); i++) {
      got = readLine(c, line, sizeof line, 1000, n0);
      if (!got && server.hasClient()) {
        Serial.println("[WIFI] Nouvelle connexion : l'ancienne est abandonnee");
        return;
      }
    }
    if (!got) {
      Serial.println("[WIFI] Aucune commande recue : connexion fermee");
      return;
    }
    s_lastActivity = millis();
    Serial.printf("[WIFI] Commande : %.60s\n", line);
    unsigned long n = 0;
    char md5[40] = "", key[40] = "";
    if (sscanf(line, "OTA %lu %39s %39s", &n, md5, key) == 3) {
      handleOta(c, n, md5, key, buf);
      if (s_restart) return;
    } else if (sscanf(line, "DOWN %lu", &n) == 1) {
      handleDown(c, n, buf);
    } else if (sscanf(line, "UP %lu", &n) == 1) {
      handleUp(c, n, buf, ref);
    } else if (strcmp(line, "QUIT") == 0) {
      return;
    } else {
      c.print("ERR commande inconnue\n");
    }
  }
}

static void wifiTask(void *) {
  for (;;) {
    ulTaskNotifyTake(pdTRUE, portMAX_DELAY);   // attend wifiOpen()
    if (!s_open) continue;
    uint8_t *buf = (uint8_t *)malloc(BUF_SIZE);
    uint8_t *ref = (uint8_t *)malloc(BUF_SIZE);
    WiFiServer server(WIFI_PORT, 1);
    server.begin();
    s_lastActivity = millis();
    while (buf && ref && !s_closeRequest && millis() - s_lastActivity < WIFI_IDLE_TIMEOUT_MS) {
      WiFiClient c = server.accept();
      if (c) {
        Serial.printf("[WIFI] Client %s connecte\n", c.remoteIP().toString().c_str());
        serveClient(server, c, buf, ref);
        c.stop();
        Serial.println("[WIFI] Client deconnecte");
        if (s_restart) {
          vTaskDelay(pdMS_TO_TICKS(1000));
          ESP.restart();
        }
      }
      vTaskDelay(pdMS_TO_TICKS(20));
    }
    server.end();
    free(buf);
    free(ref);
    if (otaActive() == OTA_WIFI) otaAbort(OTA_WIFI, "point d'acces ferme");
    WiFi.softAPdisconnect(true);
    WiFi.mode(WIFI_OFF);   // libère la RAM et coupe la radio Wi-Fi
    s_open = false;
    s_closeRequest = false;
    Serial.printf("[WIFI] Point d'acces ferme, RAM libre %u\n", (unsigned)ESP.getFreeHeap());
    bleNotifyCtrl("WIFI_CLOSED");
  }
}

// Journal des arrivées / départs du téléphone sur le point d'accès (diagnostic).
static void onWifiEvent(arduino_event_id_t ev, arduino_event_info_t info) {
  switch (ev) {
    case ARDUINO_EVENT_WIFI_AP_STACONNECTED:
      Serial.println("[WIFI] Telephone associe au point d'acces");
      break;
    case ARDUINO_EVENT_WIFI_AP_STADISCONNECTED:
      Serial.printf("[WIFI] Telephone parti (raison %u)\n", info.wifi_ap_stadisconnected.reason);
      break;
    case ARDUINO_EVENT_WIFI_AP_STAIPASSIGNED:
      Serial.println("[WIFI] Adresse IP donnee au telephone");
      break;
    default:
      break;
  }
}

void wifiInit() {
  // SSID fixe et mot de passe gardé en mémoire : Android peut se souvenir de l'accord
  // de l'utilisateur et ne pas le redemander à chaque test.
  uint8_t mac[6];
  esp_read_mac(mac, ESP_MAC_BT);
  snprintf(s_ssid, sizeof s_ssid, "%s%02X%02X", BLE_NAME_PREFIX, mac[4], mac[5]);
  Preferences p;
  p.begin("banc", false);
  if (p.getString("wifipass", s_pass, sizeof s_pass) != 12) {
    static const char al[] = "abcdefghjkmnpqrstuvwxyz23456789";
    for (int i = 0; i < 12; i++) s_pass[i] = al[esp_random() % (sizeof al - 1)];
    s_pass[12] = 0;
    p.putString("wifipass", s_pass);
  }
  p.end();
  WiFi.persistent(false);   // ne rien écrire dans la flash du Wi-Fi
  WiFi.onEvent(onWifiEvent);
  xTaskCreate(wifiTask, "wifi", WIFI_TASK_STACK, nullptr, WIFI_TASK_PRIO, &s_task);
}

const char *wifiOpen(char *ssid, size_t ssidLen, char *pass, size_t passLen) {
  snprintf(ssid, ssidLen, "%s", s_ssid);
  snprintf(pass, passLen, "%s", s_pass);
  if (s_open) {
    s_lastActivity = millis();
    return nullptr;
  }
  if (!WiFi.mode(WIFI_AP)) return "Wi-Fi indisponible";
  if (!WiFi.softAP(s_ssid, s_pass, WIFI_CHANNEL, 0, 1)) {
    WiFi.mode(WIFI_OFF);
    return "point d'acces refuse";
  }
  WiFi.setTxPower(WIFI_TX_POWER);
  Serial.printf("[WIFI] Point d'acces %s ouvert, RAM libre %u\n", s_ssid, (unsigned)ESP.getFreeHeap());
  s_open = true;
  s_closeRequest = false;
  xTaskNotifyGive(s_task);
  return nullptr;
}

void wifiClose() {
  if (s_open) s_closeRequest = true;
}

bool wifiIsOpen() { return s_open; }
