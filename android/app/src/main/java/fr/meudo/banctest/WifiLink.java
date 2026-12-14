package fr.meudo.banctest;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Wi-Fi temporaire de l'ESP32 (Android 10 et plus), API bloquante pour le thread de travail.
 * WifiNetworkSpecifier : rien n'est enregistré dans les réseaux du téléphone, Internet mobile reste
 * disponible pour les autres apps, et tout est libéré par release().
 */
final class WifiLink {

    private final ConnectivityManager cm;
    private final android.net.wifi.WifiManager wm;
    private android.net.wifi.WifiManager.WifiLock lock;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network network;
    private String joinedSsid;

    WifiLink(Context ctx) {
        cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        wm = (android.net.wifi.WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    }

    static boolean supported() { return Build.VERSION.SDK_INT >= 29; }

    /** Rejoint le point d'accès de l'ESP32 (Android peut demander l'accord de l'utilisateur). */
    void join(String ssid, String pass, long timeoutMs) throws IOException {
        if (!supported()) throw new IOException("Wi-Fi direct vers l'ESP32 : Android 10 minimum");
        if (network != null && ssid.equals(joinedSsid)) return;
        release();
        final CountDownLatch ready = new CountDownLatch(1);
        final boolean[] refused = {false};
        WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder()
                .setSsid(ssid).setWpa2Passphrase(pass).build();
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec)
                .build();
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                network = n;
                ready.countDown();
            }
            @Override public void onUnavailable() {
                refused[0] = true;
                ready.countDown();
            }
            @Override public void onLost(Network n) {
                if (n.equals(network)) network = null;
            }
        };
        cm.requestNetwork(req, callback);
        try {
            if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                release();
                throw new IOException("Wi-Fi de l'ESP32 introuvable ou accord non donné");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            release();
            throw new IOException("interrompu");
        }
        if (refused[0] || network == null) {
            release();
            throw new IOException("connexion au Wi-Fi de l'ESP32 refusée");
        }
        joinedSsid = ssid;
        // Empêche l'économie d'énergie Wi-Fi du téléphone pendant les échanges (débit régulier).
        // Pris seulement pendant la liaison avec l'ESP32 et rendu par release().
        try {
            if (wm != null && lock == null && Build.VERSION.SDK_INT >= 29) {
                lock = wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "banctest");
                lock.setReferenceCounted(false);
                lock.acquire();
            }
        } catch (RuntimeException ignored) { lock = null; }
    }

    /** Ouvre une connexion TCP vers l'ESP32 par ce réseau (et lui seul). */
    Socket open(int port, int soTimeoutMs) throws IOException {
        Network n = network;
        if (n == null) throw new IOException("Wi-Fi de l'ESP32 non connecté");
        Socket s;
        try {
            s = n.getSocketFactory().createSocket();
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (m.contains("EPERM"))
                throw new IOException("Android interdit à l'app d'utiliser le Wi-Fi de l'ESP32 (EPERM) : VPN actif, "
                        + "ou accès réseau de l'app bloqué dans les réglages");
            throw e;
        }
        try {
            s.connect(new InetSocketAddress(Proto.WIFI_HOST, port), 5000);
            s.setSoTimeout(soTimeoutMs);
            s.setTcpNoDelay(true);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) { }
            String m = String.valueOf(e.getMessage());
            if (m.contains("EPERM"))
                throw new IOException("Android interdit à l'app d'utiliser le Wi-Fi de l'ESP32 (EPERM) : VPN actif, "
                        + "ou accès réseau de l'app bloqué dans les réglages");
            throw e;
        }
    }

    /** Libère le réseau : le téléphone revient à son Wi-Fi habituel. */
    void release() {
        android.net.wifi.WifiManager.WifiLock l = lock;
        lock = null;
        if (l != null) {
            try { l.release(); } catch (RuntimeException ignored) { }
        }
        ConnectivityManager.NetworkCallback cb = callback;
        callback = null;
        network = null;
        joinedSsid = null;
        if (cb != null) {
            try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) { }
        }
    }

    /** Délai d'attente de la réponse finale après un envoi : 30 s + temps d'envoi à 10 Ko/s (très prudent). */
    static int finishTimeoutMs(long bytes) {
        return (int) Math.min(300_000, 30_000 + bytes / 10);
    }

    /** Lit une ligne ; what dit ce qu'on attendait, pour un message d'erreur utile. */
    static String readLine(InputStream in, String what) throws IOException {
        try {
            return readLine(in);
        } catch (java.net.SocketTimeoutException e) {
            throw new IOException("pas de " + what + " (délai dépassé)");
        }
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) throw new IOException("liaison Wi-Fi coupée");
            if (c == '\n') return sb.toString();
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 200) throw new IOException("réponse trop longue");
        }
    }

    static byte[] line(String s) { return (s + "\n").getBytes(StandardCharsets.UTF_8); }
}
