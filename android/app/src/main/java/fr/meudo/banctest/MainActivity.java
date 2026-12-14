package fr.meudo.banctest;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Écran unique du banc de test. Tout le travail Bluetooth et Wi-Fi se fait sur UN thread de travail.
 * Rien ne tourne quand l'app n'est pas à l'écran : onStop coupe le test, le Bluetooth et le Wi-Fi.
 */
public class MainActivity extends Activity implements View.OnClickListener, Ble.Listener, Tests.Ui {

    private static final int REQ_PERMS = 1, REQ_EXPORT = 2, REQ_BT_ON = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.FRANCE);
    private final List<Ble.Found> found = new ArrayList<>();
    private final List<String> logLines = new ArrayList<>();
    private ExecutorService worker;
    private Ble ble;
    private WifiLink wifi;
    private Tests tests;
    private SharedPreferences prefs;
    private volatile boolean running, connected;

    private TextView status, info, testHelp, summary, log;
    private Spinner devices, testList;
    private EditText count;
    private Button btnScan, btnConnect, btnRun;
    private ProgressBar progress;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("banc", MODE_PRIVATE);
        ble = new Ble(this, this);
        wifi = new WifiLink(this);
        tests = new Tests(this, ble, wifi, this);

        status = findViewById(R.id.status);
        info = findViewById(R.id.info);
        testHelp = findViewById(R.id.testHelp);
        summary = findViewById(R.id.summary);
        log = findViewById(R.id.log);
        devices = findViewById(R.id.devices);
        testList = findViewById(R.id.tests);
        count = findViewById(R.id.count);
        btnScan = findViewById(R.id.btnScan);
        btnConnect = findViewById(R.id.btnConnect);
        btnRun = findViewById(R.id.btnRun);
        progress = findViewById(R.id.progress);
        logScroll = findViewById(R.id.logScroll);
        for (int id : new int[]{R.id.btnScan, R.id.btnConnect, R.id.btnRun, R.id.btnInfo, R.id.btnExport, R.id.btnClear})
            findViewById(id).setOnClickListener(this);

        testList.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, Tests.Kind.values()));
        testList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View v, int pos, long id) {
                Tests.Kind k = Tests.Kind.values()[pos];
                testHelp.setText(k.help);
                count.setText(String.valueOf(k.defaultCount));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        String last = prefs.getString("address", null);   // dernière carte utilisée
        if (last != null) found.add(new Ble.Found(last, prefs.getString("name", last), 0));
        showDevices();
        log("Téléphone : " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        worker = Executors.newSingleThreadExecutor();
        ready();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (running) log("App en arrière-plan : test arrêté.");
        tests.requestStop();
        worker.shutdownNow();
        ble.disconnect();
        wifi.release();
        running = false;
        connected = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status.setText("Non connecté");
        showDevices();
    }

    // ---------------------------------------------------------------- boutons

    @Override
    public void onClick(View v) {
        int id = v.getId();
        int pos = devices.getSelectedItemPosition();
        Ble.Found dev = pos >= 0 && pos < found.size() ? found.get(pos) : null;

        if (id == R.id.btnScan && ready() && !running) {
            btnScan.setEnabled(false);
            status.setText("Recherche des cartes…");
            worker.execute(() -> {
                String msg;
                List<Ble.Found> list = new ArrayList<>();
                try {
                    list = ble.scan(4000);
                    int seen = ble.lastScanSeen.size();
                    msg = !list.isEmpty() ? list.size() + " carte(s) parmi " + seen + " appareils Bluetooth"
                            : seen == 0 ? "Aucun appareil Bluetooth vu : vérifiez le Bluetooth et les autorisations."
                            : "Aucune carte parmi " + seen + " appareils Bluetooth : l'ESP32 n'annonce pas le banc de test.";
                } catch (Exception e) {
                    msg = "Recherche : " + e.getMessage();
                }
                List<Ble.Found> result = list;
                String text = msg;
                log(text);
                for (String d : ble.lastScanSeen) log("  vu : " + d);
                ui.post(() -> {
                    if (!result.isEmpty()) {
                        found.clear();
                        found.addAll(result);
                    }
                    status.setText(text);
                    showDevices();
                });
            });

        } else if (id == R.id.btnConnect && ready() && !running) {
            if (connected) {
                worker.execute(() -> {
                    ble.disconnect();
                    setConnected(false, "Déconnecté");
                });
            } else if (dev == null) {
                status.setText("Cherchez d'abord une carte.");
            } else {
                prefs.edit().putString("address", dev.address).putString("name", dev.name).apply();
                status.setText("Connexion à " + dev.name + "…");
                btnConnect.setEnabled(false);
                worker.execute(() -> {
                    try {
                        ble.connect(dev.address, 10000);
                        info(ble.readInfo());
                        setConnected(true, "Connecté à " + dev.name + " (MTU " + ble.mtu + ")");
                    } catch (Exception e) {
                        setConnected(false, "Connexion impossible : " + e.getMessage());
                    }
                });
            }

        } else if (id == R.id.btnRun && running) {
            tests.requestStop();
            log("Arrêt demandé (fin de l'étape en cours)…");

        } else if (id == R.id.btnRun && dev != null && ready()) {
            Tests.Kind k = Tests.Kind.values()[testList.getSelectedItemPosition()];
            if ((k == Tests.Kind.OTA_WIFI || k == Tests.Kind.TRANSFERT || k == Tests.Kind.OTA_COUPEE) && !WifiLink.supported()) {
                status.setText("Tests Wi-Fi : Android 10 minimum.");
                return;
            }
            int n;
            try {
                n = Math.max(1, Integer.parseInt(count.getText().toString()));
            } catch (NumberFormatException e) {
                n = k.defaultCount;
            }
            int total = n;
            running = true;
            showDevices();
            progress.setProgress(0);
            summary.setText("");
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // l'écran reste allumé
            worker.execute(() -> {
                tests.run(k, total, dev.address);
                running = false;
                ui.post(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
                setConnected(ble.isConnected(), ble.isConnected() ? "Connecté" : "Non connecté");
            });

        } else if (id == R.id.btnRun) {
            status.setText("Cherchez d'abord une carte.");

        } else if (id == R.id.btnInfo && connected && !running) {
            worker.execute(() -> {
                try {
                    info(ble.readInfo());
                } catch (Exception e) {
                    log("État : " + e.getMessage());
                }
            });

        } else if (id == R.id.btnExport) {
            // l'utilisateur choisit où enregistrer : aucune autorisation de stockage nécessaire
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv")
                    .putExtra(Intent.EXTRA_TITLE, "banc-test-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.FRANCE).format(new Date()) + ".csv");
            startActivityForResult(i, REQ_EXPORT);

        } else if (id == R.id.btnClear) {
            //noinspection ResultOfMethodCallIgnored
            Tests.journal(this).delete();
            logLines.clear();
            log.setText("");
            summary.setText("");
        }
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_EXPORT && result == RESULT_OK && data != null && data.getData() != null) {
            File f = Tests.journal(this);
            try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                if (!f.exists() || out == null) throw new java.io.IOException("journal vide");
                Files.copy(f.toPath(), out);
                log("Journal exporté.");
            } catch (Exception e) {
                log("Export : " + e.getMessage());
            }
        }
        if (req == REQ_BT_ON) ready();
    }

    // ---------------------------------------------------------------- autorisations

    /** true si tout est prêt (autorisations, Bluetooth allumé), sinon le demande et renvoie false. */
    private boolean ready() {
        List<String> missing = new ArrayList<>();
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            needed.add(Manifest.permission.BLUETOOTH_SCAN);
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);   // Android 11 et moins : exigée pour chercher en Bluetooth
        }
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        for (String p : needed) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
            return false;
        }
        BluetoothAdapter ad = ble.adapter();
        if (ad == null) {
            status.setText("Ce téléphone n'a pas de Bluetooth.");
            return false;
        }
        if (!ad.isEnabled()) {
            status.setText("Activez le Bluetooth.");
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ON);
            } catch (SecurityException ignored) { }
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        if (results.length == 0) return;   // demande interrompue
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                status.setText("Autorisez « Appareils à proximité » dans les réglages de l'app.");
                return;
            }
        }
        ready();
    }

    // ---------------------------------------------------------------- affichage

    /** Liste des cartes et état des boutons. Thread de l'écran. */
    private void showDevices() {
        int pos = devices.getSelectedItemPosition();
        devices.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, found));
        if (pos >= 0 && pos < found.size()) devices.setSelection(pos);
        btnScan.setEnabled(!running);
        btnConnect.setEnabled(!running);
        btnConnect.setText(connected ? "Déconnecter" : "Connecter");
        btnRun.setText(running ? "Arrêter" : "Lancer");
        testList.setEnabled(!running);
        devices.setEnabled(!running);
    }

    private void setConnected(boolean c, String msg) {
        ui.post(() -> {
            connected = c;
            status.setText(msg);
            showDevices();
        });
    }

    @Override public void log(String line) {
        String stamped = clock.format(new Date()) + "  " + line;
        ui.post(() -> {
            logLines.add(stamped);
            if (logLines.size() > 300) logLines.remove(0);
            log.setText(String.join("\n", logLines));
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    @Override public void progress(int done, int total, int ok, int failed) {
        ui.post(() -> {
            progress.setProgress(done * 1000 / Math.max(1, total));
            summary.setText(done + " / " + total + "   ✓ " + ok + "   ✗ " + failed);
        });
    }

    @Override public void info(JSONObject j) {
        String s = j.optString("n") + "  " + j.optString("chip") + "  firmware " + j.optString("fw") + "\n"
                + "partition " + j.optString("part") + (j.optInt("val") == 1 ? " (à valider)" : "")
                + (j.optString("rbp").isEmpty() ? "" : ", retour arrière depuis " + j.optString("rbp"))
                + ", démarrages " + j.optInt("boots") + " (dernier : " + j.optString("rst") + ")\n"
                + "RAM libre " + j.optInt("heap") / 1024 + " Ko (min " + j.optInt("hmin") / 1024 + " Ko), piles restantes app "
                + j.optInt("st_app") + " / wifi " + j.optInt("st_wifi") + " / ble " + j.optInt("st_ble") + " o\n"
                + "connexions " + j.optInt("conn") + ", coupures " + j.optInt("disc") + " " + j.optJSONArray("why")
                + ", MTU " + j.optInt("mtu") + ", intervalle " + j.optString("itv") + " ms, signal " + j.optInt("rssi") + " dBm\n"
                + "Wi-Fi " + (j.optInt("wifi") != 0 ? "ouvert" : "fermé") + ", dernière mise à jour : " + j.optString("ota");
        ui.post(() -> info.setText(s));
    }

    // ---------------------------------------------------------------- Ble.Listener (thread Bluetooth)

    @Override public void onLinkLost(String why) {
        if (!running) log("Liaison perdue : " + why);
        setConnected(false, "Liaison perdue");
    }

    @Override public void onData(byte[] packet) { tests.onData(packet); }
}
