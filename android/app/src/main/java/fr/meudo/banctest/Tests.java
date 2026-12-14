package fr.meudo.banctest;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/** Scénarios de test. Tout s'exécute sur le thread de travail (bloquant). */
final class Tests {

    interface Ui {
        void log(String line);
        void progress(int done, int total, int ok, int failed);
        void info(JSONObject info);
    }

    enum Kind {
        CONNEXIONS("Connexions / déconnexions", 50,
                "Connexion complète puis déconnexion, n fois. Mesure le temps de connexion."),
        PING("Aller-retour de commandes", 200,
                "Commande PING et réponse, n fois. Mesure la latence."),
        FLUX("Flux de données (minutes)", 10,
                "L'ESP32 envoie 20 paquets/s pendant n minutes. Compte les paquets perdus."),
        OTA_BLE("Mise à jour Bluetooth", 20,
                "Envoie le firmware embarqué par Bluetooth, n fois. Vérifie le redémarrage sur l'autre partition."),
        OTA_WIFI("Mise à jour Wi-Fi", 20,
                "Même chose par le Wi-Fi temporaire de l'ESP32 (Android 10 minimum)."),
        OTA_COUPEE("Mise à jour coupée", 10,
                "Coupe l'envoi à un moment au hasard (Bluetooth puis Wi-Fi). L'ancien firmware doit rester."),
        FICHIERS("Fichiers invalides", 1,
                "Mauvaise clé, MD5 faux, fichier tronqué, pas une image, autre puce, trop gros : tout doit être refusé."),
        TRANSFERT("Transfert Wi-Fi (1 Mo)", 10,
                "1 Mo de l'ESP32 vers le téléphone puis l'inverse, n fois, avec vérification du contenu."),
        PIEGE("Firmware piégé (retour arrière)", 1,
                "Installe un firmware sans Bluetooth. L'ESP32 doit revenir seul à l'ancien (environ 1 min).");

        final String label, help;
        final int defaultCount;
        Kind(String label, int defaultCount, String help) { this.label = label; this.defaultCount = defaultCount; this.help = help; }
        @Override public String toString() { return label; }
    }

    private final Context ctx;
    private final Ble ble;
    private final WifiLink wifi;
    private volatile boolean wifiSentAll;   // otaWifi : tout le firmware est parti
    private final Journal journal;
    private final Ui ui;
    private final Random rnd = new Random();
    private volatile boolean stop;
    private String address;
    private JSONObject lastInfo;
    private int ok, failed;

    // flux DATA : compteurs mis à jour par le thread Bluetooth
    final AtomicLong dataPackets = new AtomicLong();
    final AtomicLong dataLost = new AtomicLong();
    private volatile long lastSeq = -1;
    private boolean streamOn;   // flux DATA demandé à l'ESP32 depuis la dernière connexion

    Tests(Context ctx, Ble ble, WifiLink wifi, Journal journal, Ui ui) {
        this.ctx = ctx;
        this.ble = ble;
        this.wifi = wifi;
        this.journal = journal;
        this.ui = ui;
    }

    void requestStop() { stop = true; }

    void onData(byte[] p) {
        if (p.length < 12) return;
        long seq = Proto.u32(p, 0) & 0xFFFFFFFFL;
        long prev = lastSeq;
        if (prev >= 0 && seq > prev + 1) dataLost.addAndGet(seq - prev - 1);
        lastSeq = seq;
        dataPackets.incrementAndGet();
    }

    // ---------------------------------------------------------------- lancement

    void run(Kind kind, int count, String addr) {
        stop = false;
        address = addr;
        ok = 0;
        failed = 0;
        streamOn = false;
        ui.log("=== " + kind.label + " ×" + count);
        try {
            ensureConnected();
            lastInfo = info();
            for (int i = 1; i <= count && !stop; i++) {
                try {
                    runOne(kind, i);
                } catch (IOException e) {
                    fail(kind, i, 0, 0, e.getMessage());
                    if (!recover()) {
                        ui.log("ESP32 injoignable : test arrêté");
                        break;
                    }
                }
                ui.progress(i, count, ok, failed);
            }
        } catch (IOException e) {
            ui.log("Impossible de commencer : " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try { if (ble.isConnected()) ble.command("DATA 0 0", 3000); } catch (IOException ignored) { }
            wifi.release();
        }
        ui.log("=== Fin : " + ok + " réussis, " + failed + " échecs" + (stop ? " (arrêté)" : ""));
    }

    private void runOne(Kind kind, int i) throws IOException, InterruptedException {
        switch (kind) {
            case CONNEXIONS: connexions(i); break;
            case PING: ping(i); break;
            case FLUX: flux(i); break;
            case OTA_BLE: otaFull(i, false); break;
            case OTA_WIFI: otaFull(i, true); break;
            case OTA_COUPEE: otaCut(i, i % 2 == 0); break;
            case FICHIERS: badFiles(i); break;
            case TRANSFERT: transfer(i); break;
            case PIEGE: trap(i); break;
        }
    }

    // ---------------------------------------------------------------- outils

    private void pass(Kind k, int n, long ms, long bytes, String detail) {
        ok++;
        journal.add(k.name(), n, true, ms, bytes, detail, lastInfo);
        ui.log("✓ " + n + "  " + ms + " ms  " + (detail != null ? detail : ""));
    }

    private void fail(Kind k, int n, long ms, long bytes, String detail) {
        failed++;
        journal.add(k.name(), n, false, ms, bytes, detail, lastInfo);
        ui.log("✗ " + n + "  " + detail);
    }

    private JSONObject info() throws IOException {
        JSONObject j = ble.readInfo();
        lastInfo = j;
        ui.info(j);
        return j;
    }

    private void ensureConnected() throws IOException, InterruptedException {
        if (ble.isConnected()) return;
        connectRetry(5, 1000);
    }

    /** Connexion avec un nombre d'essais borné et un délai qui double (jamais de boucle infinie). */
    private void connectRetry(int attempts, long firstDelayMs) throws IOException, InterruptedException {
        long delay = firstDelayMs;
        IOException last = null;
        for (int a = 1; a <= attempts && !stop; a++) {
            try {
                ble.connect(address, 10000);
                return;
            } catch (IOException e) {
                last = e;
                ui.log("  essai de connexion " + a + "/" + attempts + " : " + e.getMessage());
                Thread.sleep(delay);
                delay = Math.min(delay * 2, 8000);
            }
        }
        throw last != null ? last : new IOException("arrêté");
    }

    /**
     * Fin d'un échange Wi-Fi : laisse partir la fermeture TCP avant de quitter le réseau,
     * sinon l'ESP32 garde une connexion fantôme.
     */
    private void wifiDone() {
        try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        wifi.release();
    }

    /** Après un échec : se reconnecter pour continuer la série. */
    private boolean recover() throws InterruptedException {
        wifiDone();
        // Repartir d'un point d'accès neuf : l'essai suivant ne dépend pas de l'état laissé par l'échec.
        try {
            if (ble.isConnected() && ble.command("WIFI_OFF", 3000).equals("OK")) {
                for (int k = 0; k < 10 && ble.readInfo().optInt("wifi") != 0; k++) Thread.sleep(500);
            }
        } catch (IOException ignored) { }
        streamOn = false;
        try {
            if (!ble.isConnected()) connectRetry(6, 2000);
            JSONObject j = info();
            ui.log("  ESP32 : " + j.optInt("disc") + " coupures, raisons " + j.optJSONArray("why")
                    + " (0x208 = délai de supervision dépassé, 0x213 = coupé par le téléphone, 0x23E = connexion ratée)");
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Attend le redémarrage de l'ESP32 puis se reconnecte et relit INFO. */
    private JSONObject afterReboot(long waitMs, int attempts) throws IOException, InterruptedException {
        ble.disconnect();
        Thread.sleep(waitMs);
        connectRetry(attempts, 2000);
        Thread.sleep(300);   // laisse l'ESP32 valider le nouveau firmware
        return info();
    }

    // ---------------------------------------------------------------- A : connexion

    private void connexions(int n) throws IOException, InterruptedException {
        ble.disconnect();
        Thread.sleep(800);
        long t0 = SystemClock.elapsedRealtime();
        ble.connect(address, 10000);
        long ms = SystemClock.elapsedRealtime() - t0;
        JSONObject j = info();
        pass(Kind.CONNEXIONS, n, ms, 0, "MTU " + ble.mtu() + ", RAM libre " + j.optInt("heap"));
    }

    private void ping(int n) throws IOException {
        long t0 = SystemClock.elapsedRealtime();
        String r = ble.command("PING " + n, 3000);
        long ms = SystemClock.elapsedRealtime() - t0;
        if (!r.equals("PONG " + n)) throw new IOException("réponse inattendue : " + r);
        pass(Kind.PING, n, ms, 0, null);
    }

    // ---------------------------------------------------------------- E : flux

    private void flux(int minute) throws IOException, InterruptedException {
        if (minute == 1 || !streamOn || !ble.isConnected()) {
            ensureConnected();
            String r = ble.command("DATA 20 20", 3000);
            if (!r.startsWith("OK")) throw new IOException(r);
            streamOn = true;
            lastSeq = -1;   // l'ESP32 repart de 0
        }
        long p0 = dataPackets.get(), l0 = dataLost.get();
        long t0 = SystemClock.elapsedRealtime();
        for (int s = 0; s < 60 && !stop; s++) {
            Thread.sleep(1000);
            if (!ble.isConnected()) {
                streamOn = false;
                throw new IOException("liaison perdue pendant le flux (seconde " + (s + 1) + ")");
            }
        }
        long ms = SystemClock.elapsedRealtime() - t0;
        long got = dataPackets.get() - p0, lost = dataLost.get() - l0;
        JSONObject j = info();
        String d = got + " paquets reçus, " + lost + " perdus, RAM min " + j.optInt("hmin");
        if (lost == 0 && got > 0) pass(Kind.FLUX, minute, ms, got * 20, d);
        else fail(Kind.FLUX, minute, ms, got * 20, d);
    }

    // ---------------------------------------------------------------- B, C : mise à jour

    private byte[] firmware() throws IOException {
        return Firmwares.load(ctx, lastInfo.optString("chip"), false);
    }

    private void otaFull(int n, boolean viaWifi) throws IOException, InterruptedException {
        byte[] img = firmware();
        String part0 = lastInfo.optString("part");
        int boots0 = lastInfo.optInt("boots");
        long t0 = SystemClock.elapsedRealtime();
        String r;
        String note = "";
        String lostReply = null;
        if (viaWifi) {
            try {
                r = otaWifi(img, img.length, Proto.md5(img, img.length), Proto.OTA_KEY, -1);
            } catch (IOException e) {
                // Tout est parti mais la réponse DONE s'est perdue (ex. Wi-Fi coupé par le redémarrage) :
                // le Bluetooth dira, après le redémarrage, si le firmware a bien été installé.
                if (!wifiSentAll) throw e;
                ui.log("  réponse Wi-Fi perdue (" + e.getMessage() + "), vérification par Bluetooth…");
                r = null;
                note = " (réponse Wi-Fi perdue, installation confirmée par Bluetooth)";
                lostReply = e.getMessage();
            }
        } else {
            r = otaBle(img, img.length, Proto.md5(img, img.length), Proto.OTA_KEY, -1);
        }
        if (r != null) throw new IOException("refusé par l'ESP32 : " + r);
        long ms = SystemClock.elapsedRealtime() - t0;
        JSONObject j = afterReboot(2500, 8);
        String part1 = j.optString("part");
        Kind k = viaWifi ? Kind.OTA_WIFI : Kind.OTA_BLE;
        if (part1.equals(part0)) {
            String why = lostReply != null ? " (erreur Wi-Fi : " + lostReply + ")" : "";
            String last = j.optString("ota");
            throw new IOException("toujours sur " + part0 + " : le nouveau firmware n'a pas démarré" + why
                    + (last.isEmpty() ? "" : ", ESP32 : " + last));
        }
        if (j.optInt("val") != 0) throw new IOException("nouveau firmware pas encore validé");
        if (j.optInt("boots") != boots0 + 1) ui.log("  (compteur de démarrages : " + boots0 + " → " + j.optInt("boots") + ")");
        pass(k, n, ms, img.length, part0 + " → " + part1 + note);
    }

    /**
     * Envoi par Bluetooth. cutAt >= 0 : coupe la liaison après cutAt octets (test de coupure).
     * Renvoie null si l'ESP32 a accepté, sinon le message d'erreur de l'ESP32.
     */
    private String otaBle(byte[] img, long declared, String md5, String key, long cutAt) throws IOException {
        String r = ble.command("OTA " + declared + " " + md5 + " " + key, 10000);
        if (!r.startsWith("OTA_OK ")) return r;
        int window = Integer.parseInt(r.substring(7).trim());
        int chunk = ble.chunkSize();
        ble.highPriority(true);
        try {
            long sent = 0, acked = 0;
            int len = img.length;
            while (sent < len) {
                while (sent < len && sent - acked < window) {
                    int n = (int) Math.min(chunk, len - sent);
                    byte[] part = new byte[n];
                    System.arraycopy(img, (int) sent, part, 0, n);
                    ble.writeOta(part);
                    sent += n;
                    if (cutAt >= 0 && sent >= cutAt) {
                        ble.disconnect();
                        return "COUPE";
                    }
                    String early = ble.pollCtrl();   // une erreur peut arriver avant la fin de la fenêtre
                    if (early != null) {
                        if (early.startsWith("ERR")) return early;
                        if (early.startsWith("ACK ")) acked = Long.parseLong(early.substring(4).trim());
                    }
                }
                if (sent == len && len < declared) break;   // test « fichier tronqué » : on n'attend pas d'ACK
                if (sent - acked >= window || sent == len) {
                    if (acked == sent) continue;
                    String ev = ble.waitCtrl(15000);
                    if (ev.startsWith("ERR")) return ev;
                    if (!ev.startsWith("ACK ")) throw new IOException("réponse inattendue : " + ev);
                    acked = Long.parseLong(ev.substring(4).trim());
                    if (acked != sent) throw new IOException("décalage : envoyé " + sent + ", reçu " + acked);
                }
            }
            r = ble.command("OTA_END", 30000);
            return r.equals("OTA_DONE") ? null : r;
        } finally {
            ble.highPriority(false);
        }
    }

    /** Envoi par Wi-Fi (même convention que otaBle). */
    private String otaWifi(byte[] img, long declared, String md5, String key, long cutAt) throws IOException {
        String r = ble.command("WIFI_ON", 8000);
        if (!r.startsWith("WIFI ")) return r;
        String[] p = r.split(" ");
        wifiSentAll = false;
        wifi.join(p[1], p[2], 60000);
        try (Socket s = wifi.open(Integer.parseInt(p[3]), 20000)) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(WifiLink.line("OTA " + declared + " " + md5 + " " + key));
            String a = WifiLink.readLine(in, "réponse OK de l'ESP32 à la commande OTA");
            if (!a.equals("OK")) return a;
            int off = 0;
            while (off < img.length) {
                int n = Math.min(4096, img.length - off);
                if (cutAt >= 0 && off + n >= cutAt) {
                    out.write(img, off, (int) Math.max(0, cutAt - off));
                    out.flush();
                    return "COUPE";   // le socket est fermé par try-with-resources
                }
                out.write(img, off, n);
                off += n;
            }
            out.flush();
            wifiSentAll = cutAt < 0;
            // Android garde beaucoup de données en tampon : l'ESP32 n'a peut-être reçu qu'une partie
            // quand flush() rend la main. On attend DONE le temps qu'il finisse de tout recevoir.
            s.setSoTimeout(WifiLink.finishTimeoutMs(img.length));
            String end = WifiLink.readLine(in, "réponse DONE après l'envoi");
            return end.equals("DONE") ? null : end;
        } finally {
            wifiDone();
        }
    }

    private void otaCut(int n, boolean viaWifi) throws IOException, InterruptedException {
        byte[] img = firmware();
        String part0 = lastInfo.optString("part");
        long cutAt = (long) (img.length * (0.05 + 0.9 * rnd.nextDouble()));
        String how = (viaWifi ? "Wi-Fi" : "Bluetooth") + " coupé à " + (cutAt * 100 / img.length) + " %";
        String r = viaWifi ? otaWifi(img, img.length, Proto.md5(img, img.length), Proto.OTA_KEY, cutAt)
                : otaBle(img, img.length, Proto.md5(img, img.length), Proto.OTA_KEY, cutAt);
        if (!"COUPE".equals(r)) throw new IOException(how + " : " + r);
        long t0 = SystemClock.elapsedRealtime();
        Thread.sleep(1500);
        if (!ble.isConnected()) connectRetry(6, 1000);
        if (viaWifi) {
            try { ble.command("WIFI_OFF", 3000); } catch (IOException ignored) { }
        }
        JSONObject j = info();
        long ms = SystemClock.elapsedRealtime() - t0;
        if (!j.optString("part").equals(part0)) throw new IOException(how + " : la partition a changé !");
        pass(Kind.OTA_COUPEE, n, ms, cutAt, how + ", ancien firmware intact");
    }

    // ---------------------------------------------------------------- B4 : fichiers invalides

    private void badFiles(int n) throws IOException, InterruptedException {
        byte[] img = firmware();
        String md5 = Proto.md5(img, img.length);
        String part0 = lastInfo.optString("part");
        expectRefused(n, "mauvaise clé", otaBle(img, img.length, md5, "mauvaise-cle", -1));
        expectRefused(n, "MD5 faux", otaBle(img, img.length, "0123456789abcdef0123456789abcdef", Proto.OTA_KEY, -1));
        byte[] half = java.util.Arrays.copyOf(img, img.length / 2);
        expectRefused(n, "fichier tronqué", otaBle(half, img.length, md5, Proto.OTA_KEY, -1));
        byte[] notImg = img.clone();
        notImg[0] = 0;
        expectRefused(n, "pas une image ESP32", otaBle(notImg, notImg.length, Proto.md5(notImg, notImg.length), Proto.OTA_KEY, -1));
        byte[] other = Firmwares.otherChip(ctx, lastInfo.optString("chip"));
        if (other != null)
            expectRefused(n, "firmware d'une autre puce", otaBle(other, other.length, Proto.md5(other, other.length), Proto.OTA_KEY, -1));
        expectRefused(n, "trop gros", otaBle(img, 16L * 1024 * 1024, md5, Proto.OTA_KEY, -1));
        if (!ble.isConnected()) connectRetry(5, 1000);
        JSONObject j = info();
        if (!j.optString("part").equals(part0)) throw new IOException("la partition a changé !");
    }

    /** Un fichier invalide : sans réponse de l'ESP32 après le tronqué, on envoie OTA_END. */
    private void expectRefused(int n, String what, String reply) throws IOException {
        if (reply != null && reply.startsWith("ERR")) {
            pass(Kind.FICHIERS, n, 0, 0, what + " : refusé (" + reply.substring(4) + ")");
        } else {
            fail(Kind.FICHIERS, n, 0, 0, what + " : ACCEPTÉ (" + reply + ")");
        }
        try { ble.command("OTA_ABORT", 3000); } catch (IOException ignored) { }
    }

    // ---------------------------------------------------------------- D : transfert Wi-Fi

    private void transfer(int n) throws IOException {
        final int size = 1024 * 1024;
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
            if (!WifiLink.readLine(in, "réponse OK à DOWN").equals("OK")) throw new IOException("DOWN refusé");
            Proto.XorShift gen = new Proto.XorShift();
            int left = size;
            boolean same = true;
            while (left > 0) {
                int k;
                try {
                    k = in.read(buf, 0, Math.min(buf.length, left));
                } catch (java.net.SocketTimeoutException e) {
                    throw new IOException("réception bloquée après " + (size - left) / 1024 + " Ko");
                }
                if (k < 0) throw new IOException("l'ESP32 a coupé la réception après " + (size - left) / 1024 + " Ko");
                gen.fill(ref, k);
                for (int i = 0; i < k; i++) if (buf[i] != ref[i]) { same = false; break; }
                left -= k;
            }
            long down = SystemClock.elapsedRealtime() - t0;
            if (!same) throw new IOException("données reçues corrompues");

            // téléphone -> ESP32
            t0 = SystemClock.elapsedRealtime();
            out.write(WifiLink.line("UP " + size));
            if (!WifiLink.readLine(in, "réponse OK à UP").equals("OK")) throw new IOException("UP refusé");
            gen = new Proto.XorShift();
            left = size;
            while (left > 0) {
                int k = Math.min(buf.length, left);
                gen.fill(buf, k);
                out.write(buf, 0, k);
                left -= k;
            }
            out.flush();
            s.setSoTimeout(WifiLink.finishTimeoutMs(size));   // voir otaWifi
            String end = WifiLink.readLine(in, "réponse DONE à UP");
            long up = SystemClock.elapsedRealtime() - t0;
            if (!end.equals("DONE")) throw new IOException("envoi : " + end);
            out.write(WifiLink.line("QUIT"));
            pass(Kind.TRANSFERT, n, down + up, 2L * size,
                    String.format(java.util.Locale.FRANCE, "réception %.0f Ko/s, envoi %.0f Ko/s",
                            size / 1.024 / Math.max(1, down), size / 1.024 / Math.max(1, up)));
        }
    }

    // ---------------------------------------------------------------- B5 : firmware piégé

    private void trap(int n) throws IOException, InterruptedException {
        if (lastInfo.optInt("rb") != 1) throw new IOException("retour arrière non pris en charge par ce firmware : test annulé");
        byte[] img = Firmwares.load(ctx, lastInfo.optString("chip"), true);
        String part0 = lastInfo.optString("part");
        String fw0 = lastInfo.optString("b");
        long t0 = SystemClock.elapsedRealtime();
        String r = otaBle(img, img.length, Proto.md5(img, img.length), Proto.OTA_KEY, -1);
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
        if (j == null) throw new IOException("l'ESP32 n'est pas revenu (flasher par USB)");
        long ms = SystemClock.elapsedRealtime() - t0;
        if (!j.optString("part").equals(part0) || !j.optString("b").equals(fw0))
            throw new IOException("partition inattendue : " + j.optString("part"));
        pass(Kind.PIEGE, n, ms, img.length, "retour sur " + part0 + " (rejeté : " + j.optString("rbp") + ")");
    }
}
