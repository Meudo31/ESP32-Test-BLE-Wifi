package fr.meudo.banctest;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Firmwares du banc de test embarqués dans l'APK par la CI : assets/fw/&lt;puce&gt;.bin et
 * assets/fw/&lt;puce&gt;-piege.bin (puce = esp32, esp32c3, esp32s3, esp32c6…, comme INFO "chip").
 */
final class Firmwares {
    private Firmwares() { }

    static byte[] load(Context ctx, String chip, boolean trap) throws IOException {
        String name = "fw/" + chip + (trap ? "-piege" : "") + ".bin";
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IOException("pas de firmware embarqué pour " + chip + (trap ? " (piégé)" : ""));
        }
    }

    /** Un firmware d'une autre puce (pour vérifier que l'ESP32 le refuse), ou null. */
    static byte[] otherChip(Context ctx, String chip) {
        try {
            String[] names = ctx.getAssets().list("fw");
            if (names == null) return null;
            for (String n : names) {
                if (n.endsWith(".bin") && !n.contains("-piege") && !n.equals(chip + ".bin"))
                    return load(ctx, n.substring(0, n.length() - 4), false);
            }
        } catch (IOException ignored) { }
        return null;
    }
}
