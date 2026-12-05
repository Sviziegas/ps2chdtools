package com.example.ps2chdtool;

import java.util.Locale;

/** CRC32 khusus USBExtreme/OPL (bukan CRC32 biasa). */
public final class OplCrc32 {

    private static final int[] TABLE = buildTable();

    private OplCrc32() {
    }

    private static int[] buildTable() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int crc = i << 24;
            for (int bit = 8; bit > 0; bit--) {
                if (crc < 0) {
                    crc = crc << 1;
                } else {
                    crc = (crc << 1) ^ 0x04C11DB7;
                }
            }
            table[255 - i] = crc;
        }
        return table;
    }

    /** Nama permainan (maks 32 byte ASCII) -> 8 digit hex. */
    public static String computeHex(String gameName) {
        byte[] buffer = new byte[33];
        byte[] nameBytes = gameName.getBytes(java.nio.charset.Charset.forName("US-ASCII"));
        System.arraycopy(nameBytes, 0, buffer, 0, Math.min(nameBytes.length, 32));

        int crc = 0;
        int count = 0;
        do {
            int b = buffer[count++] & 0xff;
            crc = TABLE[b ^ ((crc >>> 24) & 0xff)] ^ ((crc << 8) & 0xFFFFFF00);
        } while (buffer[count - 1] != 0 && count <= 32);

        return String.format(Locale.US, "%08X", crc);
    }
}
