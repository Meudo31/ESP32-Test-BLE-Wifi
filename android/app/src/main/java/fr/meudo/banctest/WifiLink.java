package fr.meudo.banctest;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Wi-Fi temporaire de l'ESP32 (Android 10 et plus). API bloquante, pour le thread de travail.
 * WifiNetworkSpecifier : rien n'est enregistré dans les réseaux du téléphone, les autres apps gardent
 * leur Internet, et release() rend tout.
 *
 * Leçons appliquées : un VPN actif interdit d'utiliser ce réseau (erreur EPERM) ; l'économie d'énergie
 * Wi-Fi du téléphone rend les débits irréguliers, d'où un verrou « faible latence » pendant les échanges.
 */
final class WifiLink {

    static final String HOST = "192.168.4.1";

    private final ConnectivityManager cm;
    private final WifiManager wm;
    private ConnectivityManager.NetworkCallback callback;
    private WifiManager.WifiLock lock;
    private volatile Network network;
    private String joinedSsid;

    WifiLink(Context ctx) {
        cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    }

    static boolean supported() { return Build.VERSION.SDK_INT >= 29; }

    /** Rejoint le point d'accès de l'ESP32 (Android peut demander l'accord de l'utilisateur la première fois). */
    void join(String ssid, String pass, long timeoutMs) throws IOException {
        if (!supported()) throw new IOException("Wi-Fi vers l'ESP32 : Android 10 minimum");
        if (network != null && ssid.equals(joinedSsid)) return;
        release();
        CountDownLatch ready = new CountDownLatch(1);
        callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                network = n;
                ready.countDown();
            }
            @Override public void onUnavailable() { ready.countDown(); }
            @Override public void onLost(Network n) {
                if (n.equals(network)) network = null;
            }
        };
        cm.requestNetwork(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(new WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build())
                .build(), callback);
        try {
            ready.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (network == null) {
            release();
            throw new IOException("Wi-Fi de l'ESP32 introuvable, ou accord refusé");
        }
        joinedSsid = ssid;
        try {
            lock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "banctest");
            lock.setReferenceCounted(false);
            lock.acquire();
        } catch (RuntimeException e) {
            lock = null;   // pas grave : seulement des débits moins réguliers
        }
    }

    /** Connexion TCP vers l'ESP32, par ce réseau et lui seul. */
    Socket open(int port, int readTimeoutMs) throws IOException {
        Network n = network;
        if (n == null) throw new IOException("Wi-Fi de l'ESP32 non connecté");
        Socket s = null;
        try {
            s = n.getSocketFactory().createSocket();
            s.connect(new InetSocketAddress(HOST, port), 5000);
            s.setSoTimeout(readTimeoutMs);
            s.setTcpNoDelay(true);
            return s;
        } catch (IOException e) {
            if (s != null) s.close();
            if (String.valueOf(e.getMessage()).contains("EPERM"))
                throw new IOException("Android interdit d'utiliser le Wi-Fi de l'ESP32 (EPERM) : coupez le VPN, "
                        + "ou vérifiez l'accès réseau de l'app dans les réglages");
            throw e;
        }
    }

    /** Quitte le Wi-Fi de l'ESP32 : le téléphone revient à son réseau habituel. */
    void release() {
        if (lock != null) lock.release();
        lock = null;
        if (callback != null) {
            try { cm.unregisterNetworkCallback(callback); } catch (RuntimeException ignored) { }
        }
        callback = null;
        network = null;
        joinedSsid = null;
    }

    /** Lit une ligne de l'ESP32. what = ce qu'on attend, pour un message d'erreur utile. */
    static String readLine(InputStream in, String what) throws IOException {
        StringBuilder sb = new StringBuilder();
        try {
            for (int c = in.read(); c != '\n'; c = in.read()) {
                if (c < 0) throw new IOException("Wi-Fi coupé en attendant " + what);
                if (c != '\r' && sb.length() < 200) sb.append((char) c);
            }
        } catch (SocketTimeoutException e) {
            throw new IOException("pas de " + what + " (délai dépassé)");
        }
        return sb.toString();
    }

    static byte[] line(String s) { return (s + "\n").getBytes(StandardCharsets.UTF_8); }
}
