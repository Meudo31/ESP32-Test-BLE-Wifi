package fr.meudo.banctest;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Liaison Bluetooth LE avec l'ESP32. API bloquante, à n'appeler que depuis UN thread de travail,
 * jamais depuis l'écran. Une seule opération GATT à la fois.
 *
 * Leçons appliquées :
 * - aucune reconnexion automatique : c'est l'appelant qui décide, avec un nombre d'essais borné ;
 * - au plus 4 recherches par 30 s (Android bloque au-delà de 5) ; reconnexion par adresse, sans recherche ;
 * - pas de filtre matériel à la recherche : certains téléphones filtrent mal les UUID 128 bits ;
 * - chaque réponse d'Android est rattachée à SA connexion et à SON opération : une réponse tardive
 *   n'est jamais prise pour celle de l'opération suivante ;
 * - délai dépassé = liaison fermée (gatt.close()) : aucun objet GATT ne traîne (erreur 133).
 */
@SuppressLint("MissingPermission")   // permissions demandées par MainActivity avant tout appel
final class Ble {

    // Contrat avec le firmware (firmware/include/config.h)
    private static UUID uuid(String head) { return UUID.fromString(head + "-7c1e-4f3b-a8d2-6e9b3c5f0e01"); }
    static final UUID SERVICE = uuid("b5a10001");
    static final UUID CTRL = uuid("b5a10002");       // write + notify : commandes et réponses texte
    static final UUID OTA_DATA = uuid("b5a10003");   // write sans réponse : morceaux de firmware
    static final UUID DATA = uuid("b5a10004");       // notify : flux de test
    static final UUID INFO = uuid("b5a10005");       // read : état en JSON
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String NAME_PREFIX = "BancTest-";

    interface Listener {
        void onLinkLost(String why);   // liaison perdue sans qu'on l'ait demandé (thread Bluetooth)
        void onData(byte[] packet);    // paquet DATA (thread Bluetooth : rester bref)
    }

    /** Une carte trouvée par la recherche. */
    static final class Found {
        final String address, name;
        final int rssi;
        Found(String address, String name, int rssi) { this.address = address; this.name = name; this.rssi = rssi; }
        @Override public String toString() { return rssi == 0 ? name : name + "  (" + rssi + " dBm)"; }
    }

    private static final int OP_CONNECT = 1, OP_MTU = 2, OP_DISCOVER = 3, OP_SUBSCRIBE = 4, OP_READ = 5, OP_WRITE = 6;

    private final Context ctx;
    private final Listener listener;
    private final ArrayDeque<Long> scanTimes = new ArrayDeque<>();
    private final LinkedBlockingQueue<String> ctrl = new LinkedBlockingQueue<>();   // réponses de l'ESP32
    private volatile Link link;   // connexion en cours, null si aucune
    volatile int mtu = 23;
    volatile List<String> lastScanSeen = new ArrayList<>();   // tous les appareils vus (diagnostic)

    Ble(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    /** null si le téléphone n'a pas de Bluetooth. */
    BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m != null ? m.getAdapter() : null;
    }

    boolean isConnected() {
        Link l = link;
        return l != null && l.ready;
    }

    // ---------------------------------------------------------------- recherche et connexion

    /** Cherche les cartes du banc de test pendant ms millisecondes. */
    List<Found> scan(long ms) throws IOException, InterruptedException {
        BluetoothAdapter ad = usableAdapter();
        // Android refuse plus de 5 recherches en 30 s : on attend avant la 5e.
        long now = SystemClock.elapsedRealtime();
        while (!scanTimes.isEmpty() && now - scanTimes.peekFirst() > 30000) scanTimes.pollFirst();
        if (scanTimes.size() >= 4) Thread.sleep(30100 - (now - scanTimes.pollFirst()));
        scanTimes.addLast(SystemClock.elapsedRealtime());

        BluetoothLeScanner scanner = ad.getBluetoothLeScanner();
        if (scanner == null) throw new IOException("recherche Bluetooth indisponible");
        Map<String, Found> found = new LinkedHashMap<>();
        Map<String, String> seen = new LinkedHashMap<>();
        int[] error = {0};
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                ScanRecord rec = r.getScanRecord();
                String addr = r.getDevice().getAddress();
                String name = rec != null ? rec.getDeviceName() : null;
                boolean ours = (name != null && name.startsWith(NAME_PREFIX))
                        || (rec != null && rec.getServiceUuids() != null && rec.getServiceUuids().contains(new ParcelUuid(SERVICE)));
                synchronized (found) {
                    seen.put(addr, addr + "  " + (name != null ? name : "(sans nom)") + "  " + r.getRssi() + " dBm"
                            + (r.isConnectable() ? "" : "  non connectable"));
                    if (ours) {
                        Found old = found.get(addr);   // le nom n'arrive qu'avec la réponse au scan
                        if (name == null) name = old != null ? old.name : addr;
                        found.put(addr, new Found(addr, name, r.getRssi()));
                    }
                }
            }
            @Override public void onScanFailed(int code) { error[0] = code; }
        };
        scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb);
        try {
            Thread.sleep(ms);
        } finally {
            try { scanner.stopScan(cb); } catch (Exception ignored) { }   // Bluetooth coupé entre-temps
        }
        if (error[0] != 0) throw new IOException("recherche refusée par Android (code " + error[0] + ")");
        synchronized (found) {
            lastScanSeen = new ArrayList<>(seen.values());
            return new ArrayList<>(found.values());
        }
    }

    /** Connexion complète : liaison, MTU, services, abonnements. */
    void connect(String address, long timeoutMs) throws IOException {
        disconnect();
        BluetoothDevice dev = usableAdapter().getRemoteDevice(address);
        Link l = new Link();
        link = l;
        ctrl.clear();
        mtu = 23;
        try {
            l.op(OP_CONNECT, null, "connexion", timeoutMs, () -> {
                l.gatt = dev.connectGatt(ctx, false, l, BluetoothDevice.TRANSPORT_LE);
                return l.gatt != null;
            });
            l.op(OP_MTU, null, "MTU", 3000, () -> l.gatt.requestMtu(517));
            l.op(OP_DISCOVER, null, "découverte des services", 10000, () -> l.gatt.discoverServices());
            BluetoothGattService s = l.gatt.getService(SERVICE);
            if (s == null) throw new IOException("service du banc de test absent (autre firmware ?)");
            l.chCtrl = s.getCharacteristic(CTRL);
            l.chOta = s.getCharacteristic(OTA_DATA);
            l.chInfo = s.getCharacteristic(INFO);
            BluetoothGattCharacteristic chData = s.getCharacteristic(DATA);
            if (l.chCtrl == null || l.chOta == null || l.chInfo == null || chData == null)
                throw new IOException("service incomplet (firmware incompatible)");
            subscribe(l, chData);
            subscribe(l, l.chCtrl);   // en dernier : pour l'ESP32, la liaison est alors complète
            l.ready = true;
        } catch (IOException e) {
            close(l);
            throw e;
        }
    }

    /** Ferme la liaison, sans rien relancer. */
    void disconnect() {
        Link l = link;
        if (l != null) close(l);
    }

    /** Intervalle de connexion court (mise à jour) ou normal. */
    void highPriority(boolean high) {
        Link l = link;
        if (l != null && l.gatt != null) l.gatt.requestConnectionPriority(
                high ? BluetoothGatt.CONNECTION_PRIORITY_HIGH : BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
    }

    // ---------------------------------------------------------------- échanges

    JSONObject readInfo() throws IOException {
        Link l = readyLink();
        byte[] v = l.op(OP_READ, INFO, "lecture de l'état", 5000, () -> l.gatt.readCharacteristic(l.chInfo));
        try {
            return new JSONObject(new String(v != null ? v : new byte[0], StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("état illisible");
        }
    }

    /** Envoie une commande texte et renvoie la réponse de l'ESP32. */
    String command(String text, long timeoutMs) throws IOException {
        ctrl.clear();   // oublie les ACK et messages en retard
        write(CTRL, text.getBytes(StandardCharsets.UTF_8));
        String r = nextCtrl(timeoutMs);
        if (r == null) throw new IOException("pas de réponse de l'ESP32 à " + text.split(" ")[0]);
        return r;
    }

    /** Prochain message de l'ESP32 sur CTRL (réponse ou ACK), null si rien dans le délai. */
    String nextCtrl(long timeoutMs) {
        try {
            return ctrl.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Écriture sur CTRL (avec réponse) ou OTA_DATA (sans réponse : le flux est réglé par les ACK). */
    @SuppressWarnings("deprecation")
    void write(UUID ch, byte[] value) throws IOException {
        Link l = readyLink();
        BluetoothGattCharacteristic c = ch.equals(CTRL) ? l.chCtrl : l.chOta;
        int type = ch.equals(CTRL) ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        l.op(OP_WRITE, ch, "écriture", 5000, () -> {
            // la pile peut être momentanément occupée : quelques essais rapprochés, bornés
            for (int i = 0; i < 50 && l.alive; i++) {
                boolean started;
                if (Build.VERSION.SDK_INT >= 33) {
                    started = l.gatt.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS;
                } else {
                    c.setWriteType(type);
                    c.setValue(value);
                    started = l.gatt.writeCharacteristic(c);
                }
                if (started) return true;
                SystemClock.sleep(5);
            }
            return false;
        });
    }

    // ---------------------------------------------------------------- outils internes

    @SuppressWarnings("deprecation")
    private void subscribe(Link l, BluetoothGattCharacteristic c) throws IOException {
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (!l.gatt.setCharacteristicNotification(c, true) || d == null) throw new IOException("abonnement impossible");
        byte[] on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        l.op(OP_SUBSCRIBE, null, "abonnement", 5000, () -> {
            if (Build.VERSION.SDK_INT >= 33) return l.gatt.writeDescriptor(d, on) == BluetoothStatusCodes.SUCCESS;
            d.setValue(on);
            return l.gatt.writeDescriptor(d);
        });
    }

    private void close(Link l) {
        l.alive = false;
        l.ready = false;
        if (link == l) link = null;
        BluetoothGatt g = l.gatt;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
        }
        l.finish(0, null, -2, null);   // débloque l'opération en cours
    }

    private Link readyLink() throws IOException {
        Link l = link;
        if (l == null || !l.ready) throw new IOException("ESP32 non connecté");
        return l;
    }

    private BluetoothAdapter usableAdapter() throws IOException {
        BluetoothAdapter ad = adapter();
        if (ad == null) throw new IOException("ce téléphone n'a pas de Bluetooth");
        if (!ad.isEnabled()) throw new IOException("le Bluetooth est désactivé");
        return ad;
    }

    // ---------------------------------------------------------------- une connexion

    /** Une connexion et son callback : les événements d'une ancienne connexion sont ignorés. */
    private final class Link extends BluetoothGattCallback {
        volatile BluetoothGatt gatt;
        volatile boolean alive = true, ready = false;
        BluetoothGattCharacteristic chCtrl, chOta, chInfo;

        private int opKind;              // opération attendue (0 = aucune)
        private Object opKey;            // caractéristique attendue, si l'opération en vise une
        private CountDownLatch opDone;
        private int opStatus;
        private byte[] opValue;

        /** Lance une opération GATT et attend sa réponse. Délai dépassé = liaison fermée. */
        byte[] op(int kind, Object key, String what, long timeoutMs, BooleanSupplier start) throws IOException {
            CountDownLatch done = new CountDownLatch(1);
            synchronized (this) {
                opKind = kind;
                opKey = key;
                opDone = done;
                opStatus = -1;
                opValue = null;
            }
            boolean answered = false;
            if (alive && start.getAsBoolean()) {
                try {
                    answered = done.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else {
                synchronized (this) { opDone = null; }
                throw new IOException(what + " refusée par Android");
            }
            int status;
            byte[] value;
            synchronized (this) {
                status = opStatus;
                value = opValue;
                opDone = null;
            }
            if (!answered) {
                close(this);
                throw new IOException("pas de réponse (" + what + ")");
            }
            if (status == -2) throw new IOException(what + " : liaison fermée");
            if (status != BluetoothGatt.GATT_SUCCESS)
                throw new IOException(what + " : échec Bluetooth " + status + (status == 133 ? " (liaison impossible)" : ""));
            return value;
        }

        /** Réponse d'Android. kind 0 = débloque n'importe quelle opération (liaison fermée). */
        synchronized void finish(int kind, Object key, int status, byte[] value) {
            if (opDone == null || (kind != 0 && opKind != kind) || (kind != 0 && opKey != null && !opKey.equals(key))) return;
            opStatus = status;
            opValue = value;
            opDone.countDown();
        }

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (!alive) return;
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                finish(OP_CONNECT, null, status, null);
                return;
            }
            boolean wasReady = ready;
            finish(OP_CONNECT, null, status == BluetoothGatt.GATT_SUCCESS ? -3 : status, null);
            close(this);   // toujours libérer l'objet GATT
            if (wasReady) listener.onLinkLost("liaison perdue (code " + status + ")");
        }

        @Override public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            if (!alive) return;
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu;
            finish(OP_MTU, null, status, null);
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (alive) finish(OP_DISCOVER, null, status, null);
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (alive) finish(OP_SUBSCRIBE, null, status, null);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (alive) finish(OP_WRITE, c.getUuid(), status, null);
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int status) {
            if (alive) finish(OP_READ, c.getUuid(), status, v);   // Android 13 et plus
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (alive) finish(OP_READ, c.getUuid(), status, c.getValue());   // Android 12 et moins
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            if (!alive || v == null) return;   // Android 13 et plus
            if (DATA.equals(c.getUuid())) listener.onData(v);
            else if (CTRL.equals(c.getUuid())) {
                String s = new String(v, StandardCharsets.UTF_8);
                if (!s.equals("WIFI_CLOSED")) ctrl.offer(s);   // événement spontané : ce n'est pas une réponse
            }
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) onCharacteristicChanged(g, c, c.getValue());   // Android 12 et moins
        }
    }
}
