package fr.meudo.banctest;

import java.security.MessageDigest;
import java.util.UUID;

/** Contrat avec le firmware (identique à firmware/include/protocol.h et config.h). */
final class Proto {
    private Proto() { }

    private static UUID u(String head) { return UUID.fromString(head + "-7c1e-4f3b-a8d2-6e9b3c5f0e01"); }

    static final UUID SERVICE = u("b5a10001");
    static final UUID CTRL = u("b5a10002");       // write + notify : commandes et réponses texte
    static final UUID OTA_DATA = u("b5a10003");   // write sans réponse : morceaux de firmware
    static final UUID DATA = u("b5a10004");       // notify : flux de test
    static final UUID INFO = u("b5a10005");       // read : JSON d'état
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    static final String OTA_KEY = "banc-test-ota";
    static final String NAME_PREFIX = "BancTest-";
    static final String WIFI_HOST = "192.168.4.1";
    static final int MAX_VALUE = 512;

    /** Générateur des données de test Wi-Fi (le même que dans wifi_link.cpp). */
    static final class XorShift {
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

    static String md5(byte[] data, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(data, 0, len);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static int u32(byte[] b, int off) {
        return (b[off] & 0xFF) | (b[off + 1] & 0xFF) << 8 | (b[off + 2] & 0xFF) << 16 | (b[off + 3] & 0xFF) << 24;
    }
}
