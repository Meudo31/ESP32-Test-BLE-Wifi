// wifi.cpp — tâche wifi : point d'accès temporaire et serveur TCP brut (plus simple et plus léger que HTTP).
//
// Le téléphone se connecte à 192.168.4.1:WIFI_PORT et envoie une ligne de commande :
//   OTA <taille> <md5> <clé>  -> OK, puis le firmware brut -> DONE (redémarrage) ou ERR …
//   DOWN <octets>             -> OK, puis <octets> pseudo-aléatoires (le téléphone vérifie)
//   UP <octets>               -> OK, reçoit <octets> pseudo-aléatoires -> DONE ou ERR …
//   QUIT                      -> fin de la connexion
// Données de test : xorshift32, graine TEST_SEED, comme dans l'app.
//
// Leçons appliquées : envoi direct sur le socket (WiFiClient::write coupe la connexion quand lwIP
// manque de tampons), une nouvelle connexion remplace une ancienne restée muette, et l'ESP32 attend
// que le téléphone ait lu DONE avant de redémarrer.
#include "wifi.h"

#include <Arduino.h>
#include <Preferences.h>
#include <WiFi.h>
#include <errno.h>
#include <esp_random.h>
#include <lwip/sockets.h>

#include "ble.h"
#include "config.h"
#include "ota.h"

TaskHandle_t g_wifiTask;
volatile bool g_wifiOpen = false;

static const size_t BUF_SIZE = 4096;
static char s_ssid[33], s_pass[17];
static bool s_closing = false;

// Lit une commande en attente de la tâche app. Renvoie true si le Wi-Fi doit se fermer.
static bool closeAsked() {
  uint32_t cmd = 0;
  if (xTaskNotifyWait(0, UINT32_MAX, &cmd, 0) == pdTRUE) {
    if (cmd == WIFI_CMD_CLOSE) s_closing = true;
    if (cmd == WIFI_CMD_OPEN) {   // déjà ouvert : on redonne les informations
      char r[80];
      bleNotify(BLE_CTRL, r, snprintf(r, sizeof r, "WIFI %s %s %u", s_ssid, s_pass, (unsigned)WIFI_PORT));
    }
  }
  return s_closing;
}

// Envoie tout. false si erreur réelle, fermeture demandée ou WIFI_STALL_MS sans aucun progrès.
static bool sendAll(int fd, const void *data, size_t len) {
  const uint8_t *p = (const uint8_t *)data;
  uint32_t t0 = millis();
  while (len > 0 && !closeAsked()) {
    int r = send(fd, p, min(len, (size_t)1460), MSG_DONTWAIT);   // un segment TCP : ménage la RAM de lwIP
    if (r > 0) {
      p += r;
      len -= r;
      t0 = millis();
      continue;
    }
    int e = errno;
    if (r < 0 && e != EAGAIN && e != EWOULDBLOCK && e != ENOMEM) {
      Serial.printf("[WIFI] Envoi impossible : errno %d\n", e);
      return false;
    }
    if (millis() - t0 > WIFI_STALL_MS) {
      Serial.printf("[WIFI] Envoi bloque (le telephone ne lit plus), RAM libre %u\n", (unsigned)ESP.getFreeHeap());
      return false;
    }
    vTaskDelay(pdMS_TO_TICKS(5));
  }
  return len == 0;
}

// Reçoit au plus len octets. 0 si rien pendant WIFI_STALL_MS, connexion fermée ou fermeture demandée.
static size_t receive(WiFiClient &c, uint8_t *buf, size_t len) {
  uint32_t t0 = millis();
  while (!closeAsked() && millis() - t0 < WIFI_STALL_MS) {
    int r = c.read(buf, len);
    if (r > 0) return r;
    if (!c.connected()) break;
    vTaskDelay(pdMS_TO_TICKS(2));
  }
  return 0;
}

void wifiTask(void *) {
  // SSID fixe et mot de passe gardé en mémoire : Android se souvient de l'accord de l'utilisateur.
  snprintf(s_ssid, sizeof s_ssid, "%s", g_bleName);
  Preferences prefs;
  prefs.begin("banc", false);
  if (prefs.getString("wifipass", s_pass, sizeof s_pass) != 12) {
    static const char alphabet[] = "abcdefghjkmnpqrstuvwxyz23456789";
    for (int i = 0; i < 12; i++) s_pass[i] = alphabet[esp_random() % (sizeof alphabet - 1)];
    s_pass[12] = 0;
    prefs.putString("wifipass", s_pass);
  }
  prefs.end();
  WiFi.persistent(false);   // rien n'est écrit dans la flash du Wi-Fi
  WiFi.onEvent([](arduino_event_id_t ev, arduino_event_info_t info) {
    if (ev == ARDUINO_EVENT_WIFI_AP_STACONNECTED) Serial.println("[WIFI] Telephone associe");
    if (ev == ARDUINO_EVENT_WIFI_AP_STADISCONNECTED)
      Serial.printf("[WIFI] Telephone parti (raison %u)\n", info.wifi_ap_stadisconnected.reason);
  });

  for (;;) {
    uint32_t cmd = 0;
    xTaskNotifyWait(0, UINT32_MAX, &cmd, portMAX_DELAY);   // endormie tant que le Wi-Fi est fermé
    if (cmd != WIFI_CMD_OPEN) continue;

    char out[96];
    uint8_t *buf = (uint8_t *)malloc(BUF_SIZE);   // rendu à la fermeture
    if (!buf || !WiFi.mode(WIFI_AP) || !WiFi.softAP(s_ssid, s_pass, WIFI_CHANNEL, 0, 1)) {
      free(buf);
      WiFi.mode(WIFI_OFF);
      bleNotify(BLE_CTRL, out, snprintf(out, sizeof out, "ERR point d'acces impossible"));
      continue;
    }
    WiFi.setTxPower(WIFI_TX_POWER);
    g_wifiOpen = true;
    s_closing = false;
    Serial.printf("[WIFI] Point d'acces %s ouvert, RAM libre %u\n", s_ssid, (unsigned)ESP.getFreeHeap());
    bleNotify(BLE_CTRL, out, snprintf(out, sizeof out, "WIFI %s %s %u", s_ssid, s_pass, (unsigned)WIFI_PORT));

    WiFiServer server(WIFI_PORT, 1);
    server.begin();
    uint32_t lastActivity = millis();
    bool restart = false;

    while (!restart && !closeAsked() && millis() - lastActivity < WIFI_IDLE_MS) {
      WiFiClient c = server.accept();
      if (!c) {
        vTaskDelay(pdMS_TO_TICKS(20));
        continue;
      }
      c.setNoDelay(true);
      int fd = c.fd();
      Serial.println("[WIFI] Client connecte");

      // Une commande par ligne. Attente par tranches courtes : si une nouvelle connexion arrive,
      // l'ancienne est morte sans prévenir et on l'abandonne.
      char line[96];
      size_t len = 0;
      uint32_t t0 = millis();
      while (c.connected() && !closeAsked() && millis() - t0 < 30000 && !server.hasClient()) {
        int ch = c.read();
        if (ch < 0) {
          vTaskDelay(pdMS_TO_TICKS(5));
          continue;
        }
        if (ch == '\r') continue;
        if (ch != '\n' && len < sizeof line - 1) {
          line[len++] = (char)ch;
          continue;
        }
        line[len] = 0;
        len = 0;
        t0 = lastActivity = millis();
        Serial.printf("[WIFI] Commande : %.60s\n", line);

        unsigned long n = 0;
        char md5[40] = "", key[40] = "";
        if (sscanf(line, "OTA %lu %39s %39s", &n, md5, key) == 3) {
          const char *err = otaBegin(OTA_WIFI, n, md5, key);
          bool started = !err && sendAll(fd, "OK\n", 3);
          while (started && !err && g_ota.received < n) {
            size_t got = receive(c, buf, min((size_t)(n - g_ota.received), BUF_SIZE));
            if (got == 0) break;
            err = otaWrite(OTA_WIFI, buf, got);
            lastActivity = millis();
          }
          if (started && !err && g_ota.received == n) {
            err = otaEnd(OTA_WIFI);
            restart = !err;
          }
          otaAbort(OTA_WIFI, "transfert Wi-Fi interrompu");   // sans effet si terminée ou déjà en échec
          if (restart) {
            sendAll(fd, "DONE\n", 5);
            // laisse le téléphone lire DONE et fermer lui-même (2 s au plus)
            for (uint32_t w = millis(); c.connected() && millis() - w < 2000;) vTaskDelay(pdMS_TO_TICKS(20));
            break;
          }
          if (err) sendAll(fd, out, snprintf(out, sizeof out, "ERR %s\n", err));
        } else if (sscanf(line, "DOWN %lu", &n) == 1) {
          uint32_t seed = TEST_SEED;
          bool ok = sendAll(fd, "OK\n", 3);
          while (ok && n > 0) {
            size_t k = min((size_t)n, BUF_SIZE);
            for (size_t i = 0; i < k; i++) {
              seed ^= seed << 13;
              seed ^= seed >> 17;
              seed ^= seed << 5;
              buf[i] = (uint8_t)seed;
            }
            ok = sendAll(fd, buf, k);
            n -= k;
            lastActivity = millis();
          }
        } else if (sscanf(line, "UP %lu", &n) == 1) {
          uint32_t seed = TEST_SEED;
          bool same = true, ok = sendAll(fd, "OK\n", 3);
          while (ok && n > 0) {
            size_t got = receive(c, buf, min((size_t)n, BUF_SIZE));
            ok = got > 0;
            for (size_t i = 0; i < got; i++) {
              seed ^= seed << 13;
              seed ^= seed >> 17;
              seed ^= seed << 5;
              same = same && buf[i] == (uint8_t)seed;
            }
            n -= got;
            lastActivity = millis();
          }
          const char *r = same ? "DONE\n" : "ERR donnees corrompues\n";
          if (ok) sendAll(fd, r, strlen(r));
        } else if (strcmp(line, "QUIT") == 0) {
          break;
        } else {
          const char *r = "ERR commande inconnue\n";
          sendAll(fd, r, strlen(r));
        }
      }
      c.stop();
      Serial.println("[WIFI] Client deconnecte");
    }

    server.end();
    otaAbort(OTA_WIFI, "point d'acces ferme");
    if (restart) {
      vTaskDelay(pdMS_TO_TICKS(500));
      ESP.restart();
    }
    WiFi.softAPdisconnect(true);
    WiFi.mode(WIFI_OFF);   // coupe la radio Wi-Fi et rend la RAM
    free(buf);
    g_wifiOpen = false;
    Serial.printf("[WIFI] Point d'acces ferme, RAM libre %u\n", (unsigned)ESP.getFreeHeap());
    bleNotify(BLE_CTRL, "WIFI_CLOSED", 11);
  }
}
