package com.example.ps2chdtool;

import android.system.Os;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.Locale;

/**
 * Baca header CHD v5 langsung dari file descriptor.
 *
 * Dipakai supaya aplikasi bisa menentukan DVD / CD-ISO / CD lain tanpa
 * menjalankan `chdman info` dan tanpa membuka ulang path SAF. Untuk CD,
 * metadata CHT2 berisi satu entri per track; TYPE:MODE1 berarti data
 * 2048 byte/frame (ISO), sedangkan MODE1_RAW/MODE2/AUDIO bukan ISO polos.
 */
final class ChdHeader {

    static final int DVD = 0;
    static final int CD_ISO = 1;
    static final int CD_OTHER = 2;

    private static final int TAG_CHT2 = 0x43485432; // 'CHT2'
    private static final int TAG_CHCD = 0x43484344; // 'CHCD' (metadata CD lama)
    private static final int TAG_DVD = 0x44564420;  // 'DVD '

    /** Ukuran header metadata CHD (tag 4 + flag 1 + length 3 + next 8). */
    private static final int META_HEADER = 16;

    static final class Info {
        final int kind;
        /** Perkiraan ukuran hasil ekstrak, atau -1 bila tidak diketahui. */
        final long expectedBytes;

        Info(int kind, long expectedBytes) {
            this.kind = kind;
            this.expectedBytes = expectedBytes;
        }

        static Info dvd(long bytes) {
            return new Info(DVD, bytes);
        }

        static Info cdOther() {
            return new Info(CD_OTHER, -1);
        }

        String label() {
            switch (kind) {
                case DVD:
                    return "DVD";
                case CD_ISO:
                    return "CD satu track MODE1/2048";
                default:
                    return "CD multi-track/audio";
            }
        }
    }

    private ChdHeader() {
    }

    static Info inspect(FileDescriptor fd) throws IOException {
        byte[] header = new byte[124];
        readFully(fd, 0, header, header.length);
        if (!"MComprHD".equals(new String(header, 0, 8, "US-ASCII"))) {
            throw new IOException("Bukan file CHD");
        }
        long version = u32(header, 12);
        if (version != 5) {
            throw new IOException("Header CHD versi " + version + " belum didukung");
        }

        long logicalBytes = u64(header, 32);
        long metaOffset = u64(header, 48);
        long unitBytes = u32(header, 60) & 0xFFFFFFFFL;

        int tracks = 0;
        boolean dvdTag = false;
        boolean allPlain = true;
        long totalFrames = 0;
        long cdOtherBytes = 0;
        boolean cdOtherBytesKnown = true;

        long offset = metaOffset;
        for (int guard = 0; guard < 256 && offset > 0; guard++) {
            byte[] entry = new byte[META_HEADER];
            if (!readFullyQuiet(fd, offset, entry, entry.length)) {
                break;
            }
            int tag = (int) u32(entry, 0);
            long length = u24(entry, 5);
            long next = u64(entry, 8);

            if (length > 0 && length <= 65536) {
                byte[] data = new byte[(int) length];
                if (readFullyQuiet(fd, offset + META_HEADER, data, data.length)) {
                    if (tag == TAG_DVD) {
                        dvdTag = true;
                    } else if (tag == TAG_CHT2 || tag == TAG_CHCD) {
                        tracks++;
                        Track track = Track.parse(new String(data, "US-ASCII"));
                        if (track == null || !track.isPlainIso()) {
                            allPlain = false;
                        } else {
                            totalFrames += track.frames;
                        }
                        long bytes = track == null ? -1 : track.extractedBytes();
                        if (bytes >= 0) {
                            cdOtherBytes += bytes;
                        } else {
                            cdOtherBytesKnown = false;
                        }
                    }
                }
            }

            if (next == offset || next <= 0) {
                break;
            }
            offset = next;
        }

        if (dvdTag || (tracks == 0 && unitBytes == 2048)) {
            return Info.dvd(logicalBytes);
        }
        if (tracks > 0) {
            if (tracks == 1 && allPlain) {
                return new Info(CD_ISO, totalFrames * 2048L);
            }
            return new Info(CD_OTHER,
                    cdOtherBytesKnown && cdOtherBytes > 0 ? cdOtherBytes : -1);
        }
        if (unitBytes == 2448) {
            return Info.cdOther();
        }
        throw new IOException("Jenis CHD tidak dikenal (unit " + unitBytes + " byte)");
    }

    private static final class Track {
        String type;
        long frames = -1;
        long padFrames = 0;
        long pregap = 0;
        long postgap = 0;

        static Track parse(String text) {
            Track t = new Track();
            for (String token : text.replace('\0', ' ').trim().split("\\s+")) {
                int colon = token.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = token.substring(0, colon).toUpperCase(Locale.US);
                String value = token.substring(colon + 1);
                if ("TYPE".equals(key)) {
                    t.type = value.toUpperCase(Locale.US);
                } else if ("FRAMES".equals(key)) {
                    t.frames = parseLong(value, -1);
                } else if ("PAD".equals(key)) {
                    t.padFrames = parseLong(value, 0);
                } else if ("PREGAP".equals(key)) {
                    t.pregap = parseLong(value, 0);
                } else if ("POSTGAP".equals(key)) {
                    t.postgap = parseLong(value, 0);
                }
            }
            return t.type == null ? null : t;
        }

        boolean isPlainIso() {
            // MODE1/2048 single-track data CD can be represented as plain ISO.
            // Accept common subtypes; key constraints are MODE1 data and no gaps.
            boolean mode1 = "MODE1".equals(type);
            boolean audio = "AUDIO".equals(type);
            return mode1 && !audio && frames > 0 && pregap == 0 && postgap == 0;
        }

        /**
         * Perkiraan byte yang dihasilkan chdman extractcd untuk track ini.
         * Ukuran per frame mengikuti tipe track (lihat cdrom.h MAME).
         * Dipakai hanya untuk progres; nilai -1 berarti tidak diketahui.
         */
        long extractedBytes() {
            int frameBytes = frameBytes(type);
            if (frames <= 0 || frameBytes <= 0) {
                return -1;
            }
            // chdman membuang frame padding GD-ROM dari output.
            long outFrames = frames - Math.max(0, padFrames);
            if (outFrames <= 0) {
                return -1;
            }
            return outFrames * (long) frameBytes;
        }

        private static int frameBytes(String type) {
            if (type == null) {
                return -1;
            }
            String t = type.toUpperCase(Locale.US);
            if ("MODE1".equals(t) || "MODE1/2048".equals(t)
                    || "MODE2_FORM1".equals(t) || "MODE2/2048".equals(t)) {
                return 2048;
            }
            if ("MODE2".equals(t) || "MODE2/2336".equals(t)
                    || "MODE2_FORM_MIX".equals(t)) {
                return 2336;
            }
            if ("MODE2_FORM2".equals(t) || "MODE2/2324".equals(t)) {
                return 2324;
            }
            if ("MODE1_RAW".equals(t) || "MODE1/2352".equals(t)
                    || "MODE2_RAW".equals(t) || "MODE2/2352".equals(t)
                    || "CDI/2352".equals(t)
                    || "AUDIO".equals(t) || "CDG".equals(t)) {
                return 2352;
            }
            return -1;
        }
    }

    private static long parseLong(String text, long fallback) {
        try {
            return Long.parseLong(text);
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static void readFully(FileDescriptor fd, long offset, byte[] buffer, int length)
            throws IOException {
        if (!readFullyQuiet(fd, offset, buffer, length)) {
            throw new IOException("Gagal membaca header CHD");
        }
    }

    private static boolean readFullyQuiet(FileDescriptor fd, long offset,
                                          byte[] buffer, int length) {
        int done = 0;
        try {
            while (done < length) {
                int n = Os.pread(fd, buffer, done, length - done, offset + done);
                if (n <= 0) {
                    return false;
                }
                done += n;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int u32(byte[] b, int offset) {
        return ((b[offset] & 0xFF) << 24)
                | ((b[offset + 1] & 0xFF) << 16)
                | ((b[offset + 2] & 0xFF) << 8)
                | (b[offset + 3] & 0xFF);
    }

    private static long u24(byte[] b, int offset) {
        return ((b[offset] & 0xFFL) << 16)
                | ((b[offset + 1] & 0xFFL) << 8)
                | (b[offset + 2] & 0xFFL);
    }

    private static long u64(byte[] b, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (b[offset + i] & 0xFFL);
        }
        return value;
    }
}
