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

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Écran unique du banc de test.
 * Cycle de vie : rien ne tourne quand l'app n'est pas au premier plan (onStop = tout est coupé).
 */
public class MainActivity extends Activity implements Ble.Listener, Tests.Ui {

    private static final int REQ_PERMS = 1, REQ_EXPORT = 2, REQ_BT_ON = 3;
    private static final int MAX_LOG_LINES = 300;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private Ble ble;
    private WifiLink wifi;
    private Journal journal;
    private Tests tests;
    private SharedPreferences prefs;

    private TextView status, info, testHelp, summary, log;
    private Spinner devices, testList;
    private EditText count;
    private Button btnScan, btnConnect, btnRun;
    private ProgressBar progress;
    private ScrollView logScroll;

    private final List<Ble.Found> found = new ArrayList<>();
    private final ArrayList<String> logLines = new ArrayList<>();
    private volatile boolean running, connected;
    private final SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.FRANCE);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("banc", MODE_PRIVATE);
        ble = new Ble(this, this);
        wifi = new WifiLink(this);
        journal = new Journal(this);
        tests = new Tests(this, ble, wifi, journal, this);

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

        testList.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, Tests.Kind.values()));
        testList.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Tests.Kind k = Tests.Kind.values()[pos];
                testHelp.setText(k.help);
                count.setText(String.valueOf(k.defaultCount));
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });

        btnScan.setOnClickListener(v -> scan());
        btnConnect.setOnClickListener(v -> toggleConnection());
        btnRun.setOnClickListener(v -> toggleRun());
        findViewById(R.id.btnInfo).setOnClickListener(v -> readInfo());
        findViewById(R.id.btnExport).setOnClickListener(v -> export());
        findViewById(R.id.btnClear).setOnClickListener(v -> {
            journal.clear();
            logLines.clear();
            log.setText("");
            summary.setText("");
        });

        String last = prefs.getString("address", null);
        if (last != null) {
            found.add(new Ble.Found(last, prefs.getString("name", last), 0));
            refreshDevices();
        }
        log("Téléphone : " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE);
    }

    @Override
    protected void onStart() {
        super.onStart();
        worker = Executors.newSingleThreadExecutor();
        checkPermissions();
        refreshButtons();
    }

    /** L'app passe en arrière-plan : on arrête tout (test, Bluetooth, Wi-Fi). */
    @Override
    protected void onStop() {
        super.onStop();
        if (running) log("App en arrière-plan : test arrêté.");
        tests.requestStop();
        ble.disconnect();
        wifi.release();
        worker.shutdownNow();
        running = false;
        connected = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status.setText("Non connecté");
    }

    // ---------------------------------------------------------------- permissions

    private String[] neededPermissions() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            p.add(Manifest.permission.BLUETOOTH_SCAN);
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        List<String> missing = new ArrayList<>();
        for (String s : p) if (checkSelfPermission(s) != PackageManager.PERMISSION_GRANTED) missing.add(s);
        return missing.toArray(new String[0]);
    }

    private boolean checkPermissions() {
        String[] missing = neededPermissions();
        if (missing.length > 0) {
            requestPermissions(missing, REQ_PERMS);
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
        if (req != REQ_PERMS) return;
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                status.setText("Autorisez « Appareils à proximité » dans les réglages de l'app.");
                return;
            }
        }
        checkPermissions();
    }

    // ---------------------------------------------------------------- actions

    private void scan() {
        if (!checkPermissions() || running) return;
        btnScan.setEnabled(false);
        status.setText("Recherche des cartes…");
        worker.execute(() -> {
            try {
                List<Ble.Found> list = ble.scan(4000);
                ui.post(() -> {
                    found.clear();
                    found.addAll(list);
                    refreshDevices();
                    int seen = ble.lastScanSeen;
                    String msg = !list.isEmpty() ? list.size() + " carte(s) trouvée(s) parmi " + seen + " appareils Bluetooth"
                            : seen == 0 ? "Aucun appareil Bluetooth vu : vérifiez le Bluetooth et les autorisations du téléphone."
                            : "Aucune carte parmi " + seen + " appareils Bluetooth : l'ESP32 n'annonce pas le banc de test (firmware ?).";
                    status.setText(msg);
                    log("Recherche : " + msg);
                    for (String d : ble.lastScanDetails) log("  vu : " + d);
                });
            } catch (Exception e) {
                ui.post(() -> status.setText("Recherche : " + e.getMessage()));
            }
            ui.post(() -> btnScan.setEnabled(true));
        });
    }

    private Ble.Found selected() {
        int i = devices.getSelectedItemPosition();
        return i >= 0 && i < found.size() ? found.get(i) : null;
    }

    private void toggleConnection() {
        if (!checkPermissions() || running) return;
        if (connected) {
            worker.execute(() -> {
                ble.disconnect();
                onConnectionChanged(false, "Déconnecté");
            });
            return;
        }
        Ble.Found d = selected();
        if (d == null) {
            status.setText("Cherchez d'abord une carte.");
            return;
        }
        prefs.edit().putString("address", d.address).putString("name", d.name).apply();
        status.setText("Connexion à " + d.name + "…");
        btnConnect.setEnabled(false);
        worker.execute(() -> {
            try {
                ble.connect(d.address, 10000);
                JSONObject j = ble.readInfo();
                onConnectionChanged(true, "Connecté à " + d.name + " (MTU " + ble.mtu() + ")");
                info(j);
            } catch (Exception e) {
                onConnectionChanged(false, "Connexion impossible : " + e.getMessage());
            }
        });
    }

    private void readInfo() {
        if (!connected || running) return;
        worker.execute(() -> {
            try {
                info(ble.readInfo());
            } catch (Exception e) {
                log("État : " + e.getMessage());
            }
        });
    }

    private void toggleRun() {
        if (running) {
            tests.requestStop();
            log("Arrêt demandé (fin de l'étape en cours)…");
            return;
        }
        Ble.Found d = selected();
        if (d == null || !checkPermissions()) {
            status.setText("Cherchez d'abord une carte.");
            return;
        }
        Tests.Kind k = Tests.Kind.values()[testList.getSelectedItemPosition()];
        int n;
        try {
            n = Math.max(1, Integer.parseInt(count.getText().toString()));
        } catch (NumberFormatException e) {
            n = k.defaultCount;
        }
        if ((k == Tests.Kind.OTA_WIFI || k == Tests.Kind.TRANSFERT) && !WifiLink.supported()) {
            status.setText("Tests Wi-Fi : Android 10 minimum.");
            return;
        }
        final int total = n;
        running = true;
        refreshButtons();
        progress.setProgress(0);
        summary.setText("");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);   // l'écran reste allumé pendant le test
        worker.execute(() -> {
            tests.run(k, total, d.address);
            ui.post(() -> {
                running = false;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                onConnectionChanged(ble.isConnected(), ble.isConnected() ? "Connecté" : "Non connecté");
            });
        });
    }

    private void export() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/csv");
        i.putExtra(Intent.EXTRA_TITLE, "banc-test-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.FRANCE).format(new Date()) + ".csv");
        startActivityForResult(i, REQ_EXPORT);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_EXPORT && result == RESULT_OK && data != null && data.getData() != null) {
            try {
                journal.export(this, data.getData());
                log("Journal exporté.");
            } catch (Exception e) {
                log("Export : " + e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- affichage

    private void refreshDevices() {
        devices.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, found));
        refreshButtons();
    }

    private void refreshButtons() {
        btnScan.setEnabled(!running);
        btnConnect.setEnabled(!running);
        btnConnect.setText(connected ? "Déconnecter" : "Connecter");
        btnRun.setText(running ? "Arrêter" : "Lancer");
        testList.setEnabled(!running);
        devices.setEnabled(!running);
    }

    private void onConnectionChanged(boolean c, String msg) {
        ui.post(() -> {
            connected = c;
            status.setText(msg);
            refreshButtons();
        });
    }

    @Override public void log(String line) {
        ui.post(() -> {
            logLines.add(time.format(new Date()) + "  " + line);
            while (logLines.size() > MAX_LOG_LINES) logLines.remove(0);
            log.setText(String.join("\n", logLines));
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    // ---------------------------------------------------------------- Tests.Ui

    @Override public void progress(int done, int total, int ok, int failed) {
        ui.post(() -> {
            progress.setProgress(done * 1000 / Math.max(1, total));
            summary.setText(done + " / " + total + "   ✓ " + ok + "   ✗ " + failed);
        });
    }

    @Override public void info(JSONObject j) {
        String s = j.optString("n") + "  " + j.optString("chip") + "  fw " + j.optString("fw") + " (" + j.optString("b") + ")\n"
                + "partition " + j.optString("part") + (j.optInt("val") == 1 ? " (à valider)" : "")
                + (j.optString("rbp").isEmpty() ? "" : ", retour arrière depuis " + j.optString("rbp"))
                + ", démarrages " + j.optInt("boots") + ", dernier : " + j.optString("rst") + "\n"
                + "RAM libre " + j.optInt("heap") / 1024 + " Ko (min " + j.optInt("hmin") / 1024 + " Ko), piles restantes app "
                + j.optInt("st_app") + " / wifi " + j.optInt("st_wifi") + " / ble " + j.optInt("st_ble") + " o\n"
                + "connexions " + j.optInt("conn") + ", coupures " + j.optInt("disc") + " " + j.optJSONArray("why")
                + ", MTU " + j.optInt("mtu") + ", intervalle " + j.optString("itv") + " ms, signal " + j.optInt("rssi") + " dBm\n"
                + "Wi-Fi de l'ESP32 : " + (j.optInt("wifi") != 0 ? "ouvert" : "fermé") + "\n"
                + "dernière mise à jour : " + j.optString("ota");
        ui.post(() -> info.setText(s));
    }

    // ---------------------------------------------------------------- Ble.Listener

    @Override public void onLinkLost(String why) {
        if (!running) log("Liaison perdue : " + why);
        onConnectionChanged(false, "Liaison perdue");
    }

    @Override public void onData(byte[] packet) { tests.onData(packet); }

    @Override public void onEvent(String text) {
        if (text.startsWith("WIFI_CLOSED")) log("L'ESP32 a fermé son Wi-Fi.");
    }
}
