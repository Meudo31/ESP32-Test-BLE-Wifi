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
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Client Bluetooth LE, API bloquante : à n'appeler que depuis UN seul thread de travail
 * (jamais le thread de l'écran). Une seule opération GATT à la fois.
 *
 * Leçons appliquées :
 * - aucune reconnexion automatique ni relance en boucle : c'est l'appelant qui décide, avec un
 *   nombre d'essais borné ;
 * - au plus 4 scans par 30 s (Android bloque au-delà de 5) ; reconnexion directe par adresse, sans scan ;
 * - chaque callback est rattaché à SA connexion et à SON type d'opération : une réponse tardive
 *   ne peut pas être prise pour celle de l'opération suivante ;
 * - délai dépassé = liaison fermée (gatt.close()) : jamais d'objet GATT qui traîne (erreur 133).
 */
@SuppressLint("MissingPermission")   // permissions demandées par MainActivity avant tout appel
final class Ble {

    interface Listener {
        /** Liaison perdue sans qu'on l'ait demandé (thread Bluetooth). */
        void onLinkLost(String why);
        /** Paquet DATA reçu (thread Bluetooth : rester bref). */
        void onData(byte[] packet);
        /** Message CTRL non sollicité, ex. WIFI_CLOSED (thread Bluetooth). */
        void onEvent(String text);
    }

    static final class Found {
        final String address, name;
        final int rssi;
        Found(String address, String name, int rssi) { this.address = address; this.name = name; this.rssi = rssi; }
        @Override public String toString() { return name + "  (" + rssi + " dBm)"; }
    }

    private static final int OP_CONNECT = 1, OP_MTU = 2, OP_DISCOVER = 3, OP_DESCRIPTOR = 4,
            OP_READ = 5, OP_WRITE = 6;

    private final Context ctx;
    private final Listener listener;
    private final ArrayDeque<Long> scanTimes = new ArrayDeque<>();
    private final LinkedBlockingQueue<String> ctrl = new LinkedBlockingQueue<>();

    private volatile Link link;          // connexion en cours, null si aucune
    private volatile int mtu = 23;
    /** Nombre total d'appareils Bluetooth vus lors de la dernière recherche (diagnostic). */
    volatile int lastScanSeen;
    /** Détail de chaque appareil vu lors de la dernière recherche (diagnostic). */
    volatile List<String> lastScanDetails = new ArrayList<>();

    Ble(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m != null ? m.getAdapter() : null;
    }

    boolean isConnected() { Link l = link; return l != null && l.ready; }
    int mtu() { return mtu; }
    int chunkSize() { return Math.max(20, Math.min(mtu - 3, Proto.MAX_VALUE)); }

    // ---------------------------------------------------------------- recherche

    /** Cherche les cartes du banc de test pendant ms millisecondes. */
    List<Found> scan(long ms) throws IOException, InterruptedException {
        BluetoothAdapter ad = requireAdapter();
        waitScanSlot();
        BluetoothLeScanner sc = ad.getBluetoothLeScanner();
        if (sc == null) throw new IOException("scanner Bluetooth indisponible");
        final Map<String, Found> found = new LinkedHashMap<>();
        final Map<String, String> seen = new LinkedHashMap<>();
        final int[] failed = {0};
        // Pas de filtre matériel : certains téléphones filtrent mal les UUID 128 bits.
        // On trie nous-mêmes (UUID du service ou nom « BancTest-… ») et on compte tout ce qui est vu.
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                String addr = r.getDevice().getAddress();
                android.bluetooth.le.ScanRecord rec = r.getScanRecord();
                String name = rec != null ? rec.getDeviceName() : null;
                boolean ours = name != null && name.startsWith(Proto.NAME_PREFIX);
                if (!ours && rec != null && rec.getServiceUuids() != null)
                    ours = rec.getServiceUuids().contains(new ParcelUuid(Proto.SERVICE));
                synchronized (found) {
                    int nUuid = rec != null && rec.getServiceUuids() != null ? rec.getServiceUuids().size() : 0;
                    seen.put(addr, addr + "  " + (name != null ? name : "(sans nom)") + "  " + r.getRssi() + " dBm"
                            + (nUuid > 0 ? "  services " + rec.getServiceUuids() : "")
                            + (r.isConnectable() ? "" : "  non connectable"));
                    if (ours) {
                        Found old = found.get(addr);
                        if (name == null && old != null) name = old.name;
                        found.put(addr, new Found(addr, name != null ? name : addr, r.getRssi()));
                    }
                }
            }
            @Override public void onScanFailed(int errorCode) { failed[0] = errorCode; }
        };
        ScanSettings settings = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        sc.startScan(null, settings, cb);
        try {
            Thread.sleep(ms);
        } finally {
            try { sc.stopScan(cb); } catch (Exception ignored) { }   // Bluetooth coupé entre-temps
        }
        if (failed[0] != 0) throw new IOException("recherche refusée par Android (code " + failed[0] + ")");
        synchronized (found) {
            lastScanSeen = seen.size();
            lastScanDetails = new ArrayList<>(seen.values());
            return new ArrayList<>(found.values());
        }
    }

    /** Android refuse plus de 5 scans en 30 s : on s'arrête à 4. */
    private void waitScanSlot() throws InterruptedException {
        long now = SystemClock.elapsedRealtime();
        while (!scanTimes.isEmpty() && now - scanTimes.peekFirst() > 30000) scanTimes.pollFirst();
        if (scanTimes.size() >= 4) {
            long wait = 30000 - (now - scanTimes.peekFirst()) + 100;
            if (wait > 0) Thread.sleep(wait);
            scanTimes.pollFirst();
        }
        scanTimes.addLast(SystemClock.elapsedRealtime());
    }

    // ---------------------------------------------------------------- connexion

    /** Connexion complète : liaison, MTU, services, abonnements. Lève IOException en cas d'échec. */
    void connect(String address, long timeoutMs) throws IOException {
        disconnect();
        BluetoothAdapter ad = requireAdapter();
        BluetoothDevice dev = ad.getRemoteDevice(address);
        Link l = new Link();
        link = l;
        ctrl.clear();
        mtu = 23;
        try {
            l.op(OP_CONNECT, null, "connexion", timeoutMs, () -> {
                l.gatt = dev.connectGatt(ctx, false, l, BluetoothDevice.TRANSPORT_LE);
                return l.gatt != null;
            });
            try {
                l.op(OP_MTU, null, "MTU", 3000, () -> l.gatt.requestMtu(517));
            } catch (Timeout t) {
                // certains téléphones ne répondent pas : on garde la valeur par défaut, mais la liaison est fermée
                throw new IOException("pas de réponse à la demande de MTU");
            }
            l.op(OP_DISCOVER, null, "découverte des services", 10000, () -> l.gatt.discoverServices());
            BluetoothGattService s = l.gatt.getService(Proto.SERVICE);
            if (s == null) throw new IOException("service du banc de test absent (autre firmware ?)");
            l.chCtrl = s.getCharacteristic(Proto.CTRL);
            l.chOta = s.getCharacteristic(Proto.OTA_DATA);
            l.chData = s.getCharacteristic(Proto.DATA);
            l.chInfo = s.getCharacteristic(Proto.INFO);
            if (l.chCtrl == null || l.chOta == null || l.chData == null || l.chInfo == null)
                throw new IOException("service incomplet (firmware incompatible)");
            subscribe(l, l.chData);
            subscribe(l, l.chCtrl);   // en dernier : pour l'ESP32, la liaison est alors complète
            l.ready = true;
        } catch (IOException e) {
            close(l);
            throw e;
        }
    }

    /** Ferme la liaison (sans rien relancer). */
    void disconnect() {
        Link l = link;
        if (l != null) close(l);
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
        l.abort("liaison fermée");
        ctrl.offer("ERR liaison fermée");
    }

    void highPriority(boolean high) {
        Link l = link;
        if (l != null && l.gatt != null) l.gatt.requestConnectionPriority(
                high ? BluetoothGatt.CONNECTION_PRIORITY_HIGH : BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
    }

    // ---------------------------------------------------------------- échanges

    JSONObject readInfo() throws IOException {
        Link l = requireLink();
        byte[] v = l.op(OP_READ, Proto.INFO, "lecture INFO", 5000, () -> l.gatt.readCharacteristic(l.chInfo));
        try {
            return new JSONObject(new String(v != null ? v : new byte[0], StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            throw new IOException("INFO illisible");
        }
    }

    /** Envoie une commande texte et attend la réponse (les accusés ACK en attente sont vidés avant). */
    String command(String text, long timeoutMs) throws IOException {
        Link l = requireLink();
        ctrl.clear();
        write(l, l.chCtrl, text.getBytes(StandardCharsets.UTF_8), true);
        return waitCtrl(timeoutMs);
    }

    /** Prochain message CTRL (réponse ou ACK). */
    String waitCtrl(long timeoutMs) throws IOException {
        try {
            String r = ctrl.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (r == null) throw new IOException("pas de réponse de l'ESP32");
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrompu");
        }
    }

    /** Message CTRL déjà arrivé, sans attendre (null si aucun). */
    String pollCtrl() { return ctrl.poll(); }

    /** Morceau de firmware, écriture sans réponse (le flux est réglé par les ACK de l'ESP32). */
    void writeOta(byte[] chunk) throws IOException {
        Link l = requireLink();
        write(l, l.chOta, chunk, false);
    }

    private void subscribe(Link l, BluetoothGattCharacteristic c) throws IOException {
        if (!l.gatt.setCharacteristicNotification(c, true)) throw new IOException("abonnement refusé");
        BluetoothGattDescriptor d = c.getDescriptor(Proto.CCCD);
        if (d == null) throw new IOException("notifications indisponibles");
        byte[] v = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        l.op(OP_DESCRIPTOR, null, "abonnement", 5000, () -> {
            if (Build.VERSION.SDK_INT >= 33) return l.gatt.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS;
            return legacyWriteDescriptor(l.gatt, d, v);
        });
    }

    @SuppressWarnings("deprecation")
    private static boolean legacyWriteDescriptor(BluetoothGatt g, BluetoothGattDescriptor d, byte[] v) {
        d.setValue(v);
        return g.writeDescriptor(d);
    }

    private void write(Link l, BluetoothGattCharacteristic c, byte[] value, boolean withResponse) throws IOException {
        final int type = withResponse ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        l.op(OP_WRITE, c.getUuid(), "écriture", 5000, () -> {
            // la pile peut être momentanément occupée : quelques essais rapprochés, bornés
            for (int i = 0; i < 50; i++) {
                if (!l.alive) return false;
                if (startWrite(l.gatt, c, value, type)) return true;
                SystemClock.sleep(5);
            }
            return false;
        });
    }

    @SuppressWarnings("deprecation")
    private static boolean startWrite(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int type) {
        if (Build.VERSION.SDK_INT >= 33) return g.writeCharacteristic(c, v, type) == BluetoothStatusCodes.SUCCESS;
        c.setWriteType(type);
        c.setValue(v);
        return g.writeCharacteristic(c);
    }

    private Link requireLink() throws IOException {
        Link l = link;
        if (l == null || !l.ready) throw new IOException("ESP32 non connecté");
        return l;
    }

    private BluetoothAdapter requireAdapter() throws IOException {
        BluetoothAdapter ad = adapter();
        if (ad == null) throw new IOException("ce téléphone n'a pas de Bluetooth");
        if (!ad.isEnabled()) throw new IOException("le Bluetooth est désactivé");
        return ad;
    }

    private static final class Timeout extends IOException {
        Timeout(String m) { super(m); }
    }

    // ---------------------------------------------------------------- une connexion

    /** Une connexion et son callback : les événements d'une ancienne connexion sont ignorés. */
    private final class Link extends BluetoothGattCallback {
        volatile BluetoothGatt gatt;
        volatile boolean alive = true, ready = false;
        BluetoothGattCharacteristic chCtrl, chOta, chData, chInfo;

        private final Object lock = new Object();
        private int opKind;
        private Object opKey;
        private CountDownLatch opDone;
        private int opStatus;
        private byte[] opValue;

        /** Lance une opération GATT et attend son callback. Délai dépassé = liaison fermée. */
        byte[] op(int kind, Object key, String what, long timeoutMs, BooleanSupplier start) throws IOException {
            CountDownLatch done = new CountDownLatch(1);
            synchronized (lock) {
                opKind = kind;
                opKey = key;
                opDone = done;
                opStatus = -1;
                opValue = null;
            }
            if (!alive || !start.getAsBoolean()) {
                clear();
                throw new IOException(what + " refusée par Android");
            }
            boolean ok;
            try {
                ok = done.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                ok = false;
            }
            int status;
            byte[] value;
            synchronized (lock) {
                status = opStatus;
                value = opValue;
                opDone = null;
            }
            if (!ok) {
                close(this);
                throw new Timeout("pas de réponse (" + what + ")");
            }
            if (status != BluetoothGatt.GATT_SUCCESS)
                throw new IOException(what + " : échec Bluetooth " + status + (status == 133 ? " (erreur 133 : liaison impossible)" : ""));
            return value;
        }

        private void clear() { synchronized (lock) { opDone = null; } }

        private void finish(int kind, Object key, int status, byte[] value) {
            synchronized (lock) {
                if (opDone == null || opKind != kind) return;
                if (opKey != null && !opKey.equals(key)) return;
                opStatus = status;
                opValue = value;
                opDone.countDown();
            }
        }

        void abort(String why) {
            synchronized (lock) {
                if (opDone != null) {
                    opStatus = -2;
                    opDone.countDown();
                }
            }
        }

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (!alive) return;
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                finish(OP_CONNECT, null, status, null);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                boolean wasReady = ready;
                finish(OP_CONNECT, null, status == 0 ? -3 : status, null);
                close(this);   // toujours libérer l'objet GATT
                if (wasReady) listener.onLinkLost("liaison perdue (code " + status + ")");
            }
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
            if (alive) finish(OP_DESCRIPTOR, null, status, null);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (alive) finish(OP_WRITE, c.getUuid(), status, null);
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int status) {
            if (alive) finish(OP_READ, c.getUuid(), status, v);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (alive) finish(OP_READ, c.getUuid(), status, c.getValue());
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            if (alive) notified(c.getUuid(), v);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (alive) notified(c.getUuid(), c.getValue());
        }

        private void notified(java.util.UUID id, byte[] v) {
            if (v == null) return;
            if (Proto.DATA.equals(id)) {
                listener.onData(v);
            } else if (Proto.CTRL.equals(id)) {
                String s = new String(v, StandardCharsets.UTF_8);
                if (s.startsWith("WIFI_CLOSED")) listener.onEvent(s);
                else ctrl.offer(s);
            }
        }
    }
}
