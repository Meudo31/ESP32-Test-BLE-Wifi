package fr.meudo.banctest;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Les scénarios de test. Tout s'exécute sur le thread de travail (appels bloquants).
 * Chaque résultat est affiché et ajouté au journal CSV (stockage privé de l'app, effacé à la désinstallation).
 */
final class Tests {

    interface Ui {
        void log(String line);
        void progress(int done, int total, int ok, int failed);
        void info(JSONObject info);
    }

    enum Kind {
        CONNEXIONS("Connexions / déconnexions", 50, "Connexion complète puis déconnexion, n fois. Mesure le temps de connexion."),
        PING("Aller-retour de commandes", 200, "Commande PING et réponse, n fois. Mesure la latence."),
        FLUX("Flux de données (minutes)", 10, "L'ESP32 envoie 20 paquets/s pendant n minutes. Compte les paquets perdus."),
        OTA_BLE("Mise à jour Bluetooth", 20, "Envoie le firmware embarqué par Bluetooth, n fois. Vérifie le redémarrage sur l'autre partition."),
        OTA_WIFI("Mise à jour Wi-Fi", 20, "Même chose par le Wi-Fi temporaire de l'ESP32 (Android 10 minimum)."),
        OTA_COUPEE("Mise à jour coupée", 10, "Coupe l'envoi à un moment au hasard (Bluetooth puis Wi-Fi). L'ancien firmware doit rester."),
        FICHIERS("Fichiers invalides", 1, "Mauvaise clé, MD5 faux, fichier tronqué, pas une image, autre puce, trop gros : tout doit être refusé."),
        TRANSFERT("Transfert Wi-Fi (1 Mo)", 10, "1 Mo de l'ESP32 vers le téléphone puis l'inverse, n fois, avec vérification du contenu."),
        PIEGE("Firmware piégé (retour arrière)", 1, "Installe un firmware sans Bluetooth. L'ESP32 doit revenir seul à l'ancien (environ 1 min).");

        final String label, help;
        final int defaultCount;
        Kind(String label, int defaultCount, String help) { this.label = label; this.defaultCount = defaultCount; this.help = help; }
        @Override public String toString() { return label; }
    }

    static final String CSV_HEADER = "date;test;n;ok;ms;octets;ko_s;detail;fw;partition;ram_libre;ram_min;rssi;puce;telephone;android";
    private static final String OTA_KEY = "banc-test-ota";   // comme OTA_KEY du firmware

    static File journal(Context ctx) { return new File(ctx.getFilesDir(), "journal.csv"); }

    private final Context ctx;
    private final Ble ble;
    private final WifiLink wifi;
    private final Ui ui;
    private final Random rnd = new Random();
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.FRANCE);
    private volatile boolean stop;
    private Kind kind;
    private String address;
    private JSONObject lastInfo = new JSONObject();
    private int ok, failed;
    private boolean wifiSentAll;   // otaWifi : tout le firmware est parti

    // flux DATA : compteurs tenus par le thread Bluetooth
    private final AtomicLong dataPackets = new AtomicLong(), dataLost = new AtomicLong();
    private volatile long lastSeq = -1;
    private boolean streamOn;      // flux demandé à l'ESP32 depuis la dernière connexion

    Tests(Context ctx, Ble ble, WifiLink wifi, Ui ui) {
        this.ctx = ctx;
        this.ble = ble;
        this.wifi = wifi;
        this.ui = ui;
    }

    void requestStop() { stop = true; }

    /** Paquet DATA : u32 numéro, u32 temps, u32 RAM libre (little-endian). */
    void onData(byte[] p) {
        if (p.length < 12) return;
        long seq = (p[0] & 0xFFL) | (p[1] & 0xFFL) << 8 | (p[2] & 0xFFL) << 16 | (p[3] & 0xFFL) << 24;
        long prev = lastSeq;
        if (prev >= 0 && seq > prev + 1) dataLost.addAndGet(seq - prev - 1);
        lastSeq = seq;
        dataPackets.incrementAndGet();
    }

    // ---------------------------------------------------------------- déroulement

    void run(Kind k, int count, String addr) {
        kind = k;
        address = addr;
        stop = false;
        ok = 0;
        failed = 0;
        streamOn = false;
        ui.log("=== " + k.label + " ×" + count);
        try {
            if (!ble.isConnected()) connectRetry(5);
            info();
            for (int n = 1; n <= count && !stop; n++) {
                try {
                    switch (k) {
                        case CONNEXIONS: {
                            ble.disconnect();
                            Thread.sleep(800);
                            long t0 = SystemClock.elapsedRealtime();
                            ble.connect(address, 10000);
                            long ms = SystemClock.elapsedRealtime() - t0;
                            record(true, n, ms, 0, "MTU " + ble.mtu + ", RAM libre " + info().optInt("heap"));
                            break;
                        }
                        case PING: {
                            long t0 = SystemClock.elapsedRealtime();
                            String r = ble.command("PING " + n, 3000);
                            long ms = SystemClock.elapsedRealtime() - t0;
                            if (!r.equals("PONG " + n)) throw new IOException("réponse inattendue : " + r);
                            record(true, n, ms, 0, "");
                            break;
                        }
                        case FLUX: {   // une étape = une minute
                            if (!streamOn || !ble.isConnected()) {
                                if (!ble.isConnected()) connectRetry(5);
                                String r = ble.command("DATA 20 20", 3000);
                                if (!r.startsWith("OK")) throw new IOException(r);
                                streamOn = true;
                                lastSeq = -1;   // l'ESP32 repart de 0
                            }
                            long p0 = dataPackets.get(), l0 = dataLost.get(), t0 = SystemClock.elapsedRealtime();
                            for (int s = 1; s <= 60 && !stop; s++) {
                                Thread.sleep(1000);
                                if (!ble.isConnected()) {
                                    streamOn = false;
                                    throw new IOException("liaison perdue pendant le flux (seconde " + s + ")");
                                }
                            }
                            long got = dataPackets.get() - p0, lost = dataLost.get() - l0;
                            record(lost == 0 && got > 0, n, SystemClock.elapsedRealtime() - t0, got * 20,
                                    got + " paquets reçus, " + lost + " perdus, RAM min " + info().optInt("hmin"));
                            break;
                        }
                        case OTA_BLE:
                        case OTA_WIFI: {
                            byte[] img = firmware(lastInfo.optString("chip"));
                            String part0 = lastInfo.optString("part"), r, note = "";
                            long t0 = SystemClock.elapsedRealtime();
                            if (k == Kind.OTA_BLE) {
                                r = otaBle(img, img.length, md5(img), OTA_KEY, -1);
                            } else {
                                try {
                                    r = otaWifi(img, -1);
                                } catch (IOException e) {
                                    // Tout est parti mais la réponse s'est perdue : le Bluetooth dira, après le
                                    // redémarrage, si le nouveau firmware tourne.
                                    if (!wifiSentAll) throw e;
                                    r = null;
                                    note = " (réponse Wi-Fi perdue : " + e.getMessage() + ")";
                                }
                            }
                            if (r != null) throw new IOException("refusé par l'ESP32 : " + r);
                            long ms = SystemClock.elapsedRealtime() - t0;
                            ble.disconnect();
                            Thread.sleep(2500);   // redémarrage de l'ESP32
                            connectRetry(8);
                            Thread.sleep(300);    // le temps que l'ESP32 valide le nouveau firmware
                            JSONObject j = info();
                            if (j.optString("part").equals(part0))
                                throw new IOException("toujours sur " + part0 + " : le nouveau firmware n'a pas démarré" + note
                                        + ", ESP32 : " + j.optString("ota"));
                            if (j.optInt("val") != 0) throw new IOException("nouveau firmware pas validé");
                            record(true, n, ms, img.length, part0 + " → " + j.optString("part") + note);
                            break;
                        }
                        case OTA_COUPEE: {
                            byte[] img = firmware(lastInfo.optString("chip"));
                            String part0 = lastInfo.optString("part");
                            boolean viaWifi = n % 2 == 0;
                            long cutAt = (long) (img.length * (0.05 + 0.9 * rnd.nextDouble()));
                            String how = (viaWifi ? "Wi-Fi" : "Bluetooth") + " coupé à " + (cutAt * 100 / img.length) + " %";
                            String r = viaWifi ? otaWifi(img, cutAt) : otaBle(img, img.length, md5(img), OTA_KEY, cutAt);
                            if (!"COUPE".equals(r)) throw new IOException(how + " : " + r);
                            long t0 = SystemClock.elapsedRealtime();
                            Thread.sleep(1500);
                            if (!ble.isConnected()) connectRetry(6);
                            if (viaWifi) ble.command("WIFI_OFF", 3000);
                            if (!info().optString("part").equals(part0)) throw new IOException(how + " : la partition a changé !");
                            record(true, n, SystemClock.elapsedRealtime() - t0, cutAt, how + ", ancien firmware intact");
                            break;
                        }
                        case FICHIERS: {
                            String chip = lastInfo.optString("chip"), part0 = lastInfo.optString("part");
                            byte[] img = firmware(chip);
                            String md5 = md5(img);
                            expectRefused(n, "mauvaise clé", otaBle(img, img.length, md5, "mauvaise-cle", -1));
                            expectRefused(n, "MD5 faux", otaBle(img, img.length, "0123456789abcdef0123456789abcdef", OTA_KEY, -1));
                            expectRefused(n, "fichier tronqué", otaBle(Arrays.copyOf(img, img.length / 2), img.length, md5, OTA_KEY, -1));
                            byte[] notImage = img.clone();
                            notImage[0] = 0;
                            expectRefused(n, "pas une image ESP32", otaBle(notImage, notImage.length, md5(notImage), OTA_KEY, -1));
                            String other = chip.equals("esp32c3") ? "esp32" : "esp32c3";
                            byte[] otherImg = firmware(other);
                            expectRefused(n, "firmware " + other, otaBle(otherImg, otherImg.length, md5(otherImg), OTA_KEY, -1));
                            expectRefused(n, "trop gros", otaBle(img, 16L << 20, md5, OTA_KEY, -1));
                            if (!ble.isConnected()) connectRetry(5);
                            if (!info().optString("part").equals(part0)) throw new IOException("la partition a changé !");
                            break;
                        }
                        case TRANSFERT: {
                            final int size = 1 << 20;
                            String r = ble.command("WIFI_ON", 8000);
                            if (!r.startsWith("WIFI ")) throw new IOException(r);
                            String[] p = r.split(" ");
                            wifi.join(p[1], p[2], 60000);   // gardé d'un essai à l'autre
                            try (Socket s = wifi.open(Integer.parseInt(p[3]), 15000)) {
                                OutputStream out = s.getOutputStream();
                                InputStream in = s.getInputStream();
                                byte[] buf = new byte[8192], ref = new byte[8192];

                                // ESP32 -> téléphone
                                long t0 = SystemClock.elapsedRealtime();
                                out.write(WifiLink.line("DOWN " + size));
                                if (!WifiLink.readLine(in, "réponse à DOWN").equals("OK")) throw new IOException("DOWN refusé");
                                XorShift gen = new XorShift();
                                for (int left = size; left > 0; ) {
                                    int got;
                                    try {
                                        got = in.read(buf, 0, Math.min(buf.length, left));
                                    } catch (java.net.SocketTimeoutException e) {
                                        throw new IOException("réception bloquée après " + (size - left) / 1024 + " Ko");
                                    }
                                    if (got < 0) throw new IOException("l'ESP32 a coupé après " + (size - left) / 1024 + " Ko");
                                    gen.fill(ref, got);
                                    for (int i = 0; i < got; i++)
                                        if (buf[i] != ref[i]) throw new IOException("données reçues corrompues");
                                    left -= got;
                                }
                                long down = SystemClock.elapsedRealtime() - t0;

                                // téléphone -> ESP32
                                t0 = SystemClock.elapsedRealtime();
                                out.write(WifiLink.line("UP " + size));
                                if (!WifiLink.readLine(in, "réponse à UP").equals("OK")) throw new IOException("UP refusé");
                                gen = new XorShift();
                                for (int left = size; left > 0; ) {
                                    int part = Math.min(buf.length, left);
                                    gen.fill(buf, part);
                                    out.write(buf, 0, part);
                                    left -= part;
                                }
                                out.flush();
                                s.setSoTimeout(finishTimeout(size));
                                r = WifiLink.readLine(in, "réponse DONE à UP");
                                long up = SystemClock.elapsedRealtime() - t0;
                                if (!r.equals("DONE")) throw new IOException("envoi : " + r);
                                out.write(WifiLink.line("QUIT"));
                                record(true, n, down + up, 2L * size, String.format(Locale.FRANCE,
                                        "réception %.0f Ko/s, envoi %.0f Ko/s", size / 1.024 / Math.max(1, down), size / 1.024 / Math.max(1, up)));
                            }
                            break;
                        }
                        case PIEGE: {
                            byte[] img = firmware(lastInfo.optString("chip") + "-piege");
                            String part0 = lastInfo.optString("part");
                            long t0 = SystemClock.elapsedRealtime();
                            String r = otaBle(img, img.length, md5(img), OTA_KEY, -1);
                            if (r != null) throw new IOException("firmware piégé refusé : " + r);
                            ui.log("  firmware piégé installé, attente du retour arrière (jusqu'à 3 min)…");
                            ble.disconnect();
                            Thread.sleep(25000);   // le piège redémarre au bout de 30 s
                            JSONObject j = null;
                            for (int a = 0; a < 15 && !stop && j == null; a++) {
                                try {
                                    ble.connect(address, 8000);
                                    j = info();
                                } catch (IOException e) {
                                    Thread.sleep(10000);
                                }
                            }
                            if (j == null) throw new IOException("l'ESP32 n'est pas revenu (le reflasher par USB)");
                            if (!j.optString("part").equals(part0)) throw new IOException("partition inattendue : " + j.optString("part"));
                            record(true, n, SystemClock.elapsedRealtime() - t0, img.length,
                                    "retour sur " + part0 + " (rejeté : " + j.optString("rbp") + ")");
                            break;
                        }
                    }
                } catch (IOException e) {
                    record(false, n, 0, 0, e.getMessage());
                    // Repartir propre pour l'essai suivant : Wi-Fi de l'ESP32 refermé, Bluetooth rétabli.
                    wifiDone();
                    streamOn = false;
                    try {
                        if (!ble.isConnected()) connectRetry(6);
                        if (ble.command("WIFI_OFF", 3000).equals("OK"))
                            for (int w = 0; w < 10 && info().optInt("wifi") != 0; w++) Thread.sleep(500);
                        JSONObject j = info();
                        ui.log("  ESP32 : " + j.optInt("disc") + " coupures, raisons " + j.optJSONArray("why")
                                + " (0x208 = délai dépassé, 0x213 = coupé par le téléphone, 0x23E = connexion ratée)");
                    } catch (IOException e2) {
                        ui.log("ESP32 injoignable : test arrêté");
                        break;
                    }
                }
                ui.progress(n, count, ok, failed);
            }
        } catch (IOException e) {
            ui.log("Impossible de commencer : " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                if (ble.isConnected()) ble.command("DATA 0 0", 3000);
            } catch (IOException ignored) { }
            wifi.release();
        }
        ui.log("=== Fin : " + ok + " réussis, " + failed + " échecs" + (stop ? " (arrêté)" : ""));
    }

    // ---------------------------------------------------------------- mises à jour

    /**
     * Envoie un firmware par Bluetooth. cutAt >= 0 : coupe la liaison après cutAt octets.
     * Renvoie null si l'ESP32 l'a installé, "COUPE" si coupé, sinon la réponse de l'ESP32.
     */
    private String otaBle(byte[] img, long declared, String md5, String key, long cutAt) throws IOException {
        String r = ble.command("OTA " + declared + " " + md5 + " " + key, 10000);
        if (!r.startsWith("OTA_OK ")) return r;
        int window = Integer.parseInt(r.substring(7).trim());   // octets envoyés avant d'attendre un ACK
        int chunk = Math.max(20, Math.min(ble.mtu - 3, 512));
        ble.highPriority(true);
        try {
            int sent = 0;
            long acked = 0;
            while (sent < img.length) {
                while (sent < img.length && sent - acked < window) {
                    int k = Math.min(chunk, img.length - sent);
                    ble.write(Ble.OTA_DATA, Arrays.copyOfRange(img, sent, sent + k));
                    sent += k;
                    if (cutAt >= 0 && sent >= cutAt) {
                        ble.disconnect();
                        return "COUPE";
                    }
                    String early = ble.nextCtrl(0);   // un refus peut arriver avant la fin de la fenêtre
                    if (early != null && early.startsWith("ERR")) return early;
                    if (early != null && early.startsWith("ACK ")) acked = Long.parseLong(early.substring(4).trim());
                }
                if (sent == img.length && img.length < declared) break;   // fichier tronqué : pas d'ACK final
                while (acked < sent && (sent - acked >= window || sent == img.length)) {
                    String ev = ble.nextCtrl(15000);
                    if (ev == null) throw new IOException("pas d'accusé de réception de l'ESP32");
                    if (ev.startsWith("ERR")) return ev;
                    if (!ev.startsWith("ACK ")) throw new IOException("réponse inattendue : " + ev);
                    acked = Long.parseLong(ev.substring(4).trim());
                }
            }
            r = ble.command("OTA_END", 30000);
            return r.equals("OTA_DONE") ? null : r;
        } finally {
            ble.highPriority(false);
        }
    }

    /** Envoie un firmware par le Wi-Fi de l'ESP32 (mêmes réponses que otaBle). */
    private String otaWifi(byte[] img, long cutAt) throws IOException {
        wifiSentAll = false;
        String r = ble.command("WIFI_ON", 8000);
        if (!r.startsWith("WIFI ")) return r;
        String[] p = r.split(" ");
        wifi.join(p[1], p[2], 60000);
        try (Socket s = wifi.open(Integer.parseInt(p[3]), 20000)) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(WifiLink.line("OTA " + img.length + " " + md5(img) + " " + OTA_KEY));
            r = WifiLink.readLine(in, "réponse à la commande OTA");
            if (!r.equals("OK")) return r;
            if (cutAt >= 0) {
                out.write(img, 0, (int) cutAt);
                out.flush();
                return "COUPE";   // le socket se ferme en sortant
            }
            out.write(img);
            out.flush();
            wifiSentAll = true;
            // Android garde beaucoup de données en tampon : flush() rend la main bien avant que l'ESP32
            // ait tout reçu. On attend DONE le temps qu'il faut.
            s.setSoTimeout(finishTimeout(img.length));
            r = WifiLink.readLine(in, "réponse DONE");
            return r.equals("DONE") ? null : r;
        } finally {
            wifiDone();
        }
    }

    /** Un fichier invalide doit être refusé ; on annule ensuite la mise à jour côté ESP32. */
    private void expectRefused(int n, String what, String reply) throws IOException {
        boolean refused = reply != null && reply.startsWith("ERR");
        record(refused, n, 0, 0, what + (refused ? " : refusé (" + reply.substring(4) + ")" : " : ACCEPTÉ (" + reply + ")"));
        ble.command("OTA_ABORT", 3000);
    }

    // ---------------------------------------------------------------- outils

    /** Note un résultat : écran et journal CSV. */
    private void record(boolean success, int n, long ms, long bytes, String detail) {
        if (success) ok++;
        else failed++;
        ui.log((success ? "✓ " : "✗ ") + n + "  " + (success ? ms + " ms  " : "") + detail);
        File f = journal(ctx);
        boolean header = !f.exists();
        try (FileWriter w = new FileWriter(f, true)) {
            if (header) w.write(CSV_HEADER + "\n");
            JSONObject j = lastInfo;
            w.write(String.join(";", dateFormat.format(new Date()), kind.name(), String.valueOf(n), success ? "OK" : "ECHEC",
                    String.valueOf(ms), String.valueOf(bytes),
                    String.format(Locale.FRANCE, "%.1f", ms > 0 && bytes > 0 ? bytes / 1.024 / ms : 0.0),
                    detail.replace(';', ',').replace('\n', ' '), j.optString("fw"), j.optString("part"),
                    j.optString("heap"), j.optString("hmin"), j.optString("rssi"), j.optString("chip"),
                    Build.MANUFACTURER + " " + Build.MODEL, Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")") + "\n");
        } catch (IOException ignored) {
            // stockage plein : le résultat reste affiché
        }
    }

    private JSONObject info() throws IOException {
        lastInfo = ble.readInfo();
        ui.info(lastInfo);
        return lastInfo;
    }

    /** Connexion avec un nombre d'essais borné et un délai qui double : jamais de boucle infinie. */
    private void connectRetry(int attempts) throws IOException, InterruptedException {
        long delay = 1000;
        for (int a = 1; ; a++) {
            try {
                ble.connect(address, 10000);
                return;
            } catch (IOException e) {
                ui.log("  essai de connexion " + a + "/" + attempts + " : " + e.getMessage());
                if (a >= attempts || stop) throw e;
            }
            Thread.sleep(delay);
            delay = Math.min(delay * 2, 8000);
        }
    }

    /** Quitte le Wi-Fi de l'ESP32, après avoir laissé partir la fermeture TCP (sinon connexion fantôme). */
    private void wifiDone() {
        SystemClock.sleep(300);
        wifi.release();
    }

    /** Firmware embarqué dans l'APK par la CI : assets/fw/<nom>.bin (nom = puce, ou puce-piege). */
    private byte[] firmware(String name) throws IOException {
        try (InputStream in = ctx.getAssets().open("fw/" + name + ".bin")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            for (int k; (k = in.read(buf)) > 0; ) out.write(buf, 0, k);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IOException("pas de firmware embarqué « " + name + " »");
        }
    }

    private static String md5(byte[] data) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("MD5").digest(data)) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Délai d'attente de la réponse finale après un envoi : 30 s + temps d'envoi à 10 Ko/s (très prudent). */
    private static int finishTimeout(long bytes) { return (int) Math.min(300_000, 30_000 + bytes / 10); }

    /** Données de test Wi-Fi : xorshift32, graine TEST_SEED du firmware. */
    private static final class XorShift {
        private int s = 0x2545F491;
        void fill(byte[] b, int n) {
            for (int i = 0; i < n; i++) {
                s ^= s << 13;
                s ^= s >>> 17;
                s ^= s << 5;
                b[i] = (byte) s;
            }
        }
    }
}
