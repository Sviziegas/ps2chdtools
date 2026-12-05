package com.example.ps2chdtool;

/** Deteksi filesystem dari boot sector USB (read-only). */
public final class UsbFilesystem {

    private UsbFilesystem() {
    }

    public static String detect(UsbScsi scsi) {
        try {
            int blockSize = (int) Math.max(512, scsi.blockSize());
            byte[] sector = new byte[blockSize];
            scsi.read(0, 1, sector);

            String direct = identify(sector);
            if (direct != null) {
                return direct + " (superfloppy)";
            }

            if (sector[510] != 0x55 || (sector[511] & 0xff) != 0xAA) {
                return "tidak dikenal (boot sector tidak valid)";
            }

            StringBuilder found = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                int off = 446 + i * 16;
                int type = sector[off + 4] & 0xff;
                long start = le32(sector, off + 8);
                if (type == 0 || start <= 0) {
                    continue;
                }
                byte[] part = new byte[blockSize];
                scsi.read(start, 1, part);
                String fs = identify(part);
                if (fs == null) {
                    fs = "tipe 0x" + Integer.toHexString(type);
                }
                if (found.length() > 0) {
                    found.append("; ");
                }
                found.append("partisi ").append(i + 1).append(": ").append(fs);
            }
            return found.length() == 0 ? "tidak ada partisi terbaca" : found.toString();
        } catch (Throwable t) {
            return "gagal deteksi: " + t.getMessage();
        }
    }

    private static String identify(byte[] s) {
        if (s.length < 512) {
            return null;
        }
        if (matches(s, 3, "EXFAT   ")) {
            return "exFAT" + labelUtf16(s, 96);
        }
        if (matches(s, 3, "NTFS    ")) {
            return "NTFS";
        }
        if (matches(s, 82, "FAT32   ")) {
            return "FAT32" + label(s, 71);
        }
        if (matches(s, 54, "FAT16   ") || matches(s, 54, "FAT12   ")) {
            return "FAT16/12" + label(s, 54);
        }
        return null;
    }

    private static boolean matches(byte[] s, int offset, String text) {
        if (offset + text.length() > s.length) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (s[offset + i] != (byte) text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String labelUtf16(byte[] s, int offset) {
        if (offset + 22 > s.length) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            int c = (s[offset + i * 2] & 0xff) | ((s[offset + i * 2 + 1] & 0xff) << 8);
            if (c == 0) {
                break;
            }
            sb.append((char) c);
        }
        String value = sb.toString().trim();
        return value.length() == 0 ? "" : " [" + value + "]";
    }

    private static String label(byte[] s, int offset) {
        if (offset + 11 > s.length) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 11; i++) {
            int c = s[offset + i] & 0xff;
            if (c >= 32 && c < 127) {
                sb.append((char) c);
            }
        }
        String value = sb.toString().trim();
        return value.length() == 0 ? "" : " [" + value + "]";
    }

    private static long le32(byte[] b, int off) {
        if (off + 4 > b.length) {
            return 0;
        }
        return ((long) (b[off] & 0xff))
                | ((long) (b[off + 1] & 0xff) << 8)
                | ((long) (b[off + 2] & 0xff) << 16)
                | ((long) (b[off + 3] & 0xff) << 24);
    }
}
