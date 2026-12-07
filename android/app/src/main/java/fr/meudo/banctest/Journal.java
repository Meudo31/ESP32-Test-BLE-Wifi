package fr.meudo.banctest;

import android.content.Context;
import android.net.Uri;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Journal CSV des tests, dans le stockage privé de l'app (effacé à la désinstallation).
 * L'export passe par le sélecteur de fichiers d'Android : c'est l'utilisateur qui choisit où.
 */
final class Journal {

    static final String HEADER = "date;test;n;ok;ms;octets;ko_s;detail;fw;partition;ram_libre;ram_min;rssi;puce;telephone;android";

    private final File file;
    private final String phone = Build.MANUFACTURER + " " + Build.MODEL;
    private final String android = Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
    private final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.FRANCE);

    Journal(Context ctx) {
        file = new File(ctx.getFilesDir(), "journal.csv");
    }

    /** Une ligne de résultat. info peut être null. */
    synchronized void add(String test, int n, boolean ok, long ms, long bytes, String detail, org.json.JSONObject info) {
        double kos = ms > 0 && bytes > 0 ? bytes / 1.024 / ms : 0;
        String row = String.join(";",
                fmt.format(new Date()), test, String.valueOf(n), ok ? "OK" : "ECHEC", String.valueOf(ms),
                String.valueOf(bytes), String.format(Locale.FRANCE, "%.1f", kos), clean(detail),
                info != null ? info.optString("fw") : "", info != null ? info.optString("part") : "",
                info != null ? info.optString("heap") : "", info != null ? info.optString("hmin") : "",
                info != null ? info.optString("rssi") : "", info != null ? info.optString("chip") : "",
                clean(phone), clean(android));
        boolean header = !file.exists();
        try (FileWriter w = new FileWriter(file, true)) {
            if (header) w.write(HEADER + "\n");
            w.write(row + "\n");
        } catch (IOException ignored) {
            // stockage plein : le résultat reste visible à l'écran
        }
    }

    synchronized void clear() {
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    synchronized void export(Context ctx, Uri uri) throws IOException {
        if (!file.exists()) throw new IOException("journal vide");
        try (InputStream in = new FileInputStream(file);
             OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new IOException("fichier impossible à créer");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace(';', ',').replace('\n', ' ');
    }
}
