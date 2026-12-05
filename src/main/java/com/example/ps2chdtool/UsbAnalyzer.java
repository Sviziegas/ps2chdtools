package com.example.ps2chdtool;

import java.util.Arrays;
import java.util.Locale;

/** Analisis USB read-only: MBR, partisi, BPB FAT32/exFAT, dan peringatan dasar. */
public final class UsbAnalyzer {

    public interface Logger {
        void log(String message);
    }

    public static final class Result {
        public final String summary;
        public final String detail;
        public final boolean hasWarning;
        public Result(String summary, String detail, boolean hasWarning) {
            this.summary = summary;
            this.detail = detail;
            this.hasWarning = hasWarning;
        }
    }

    private UsbAnalyzer() {
    }

    public static Result analyze(UsbScsi scsi, final Logger logger) throws Exception {
        final StringBuilder detail = new StringBuilder();
        final boolean[] warn = new boolean[]{false};
        final Logger out = new Logger() {
            @Override
            public void log(String message) {
                if (logger != null) logger.log(message);
                detail.append(message).append('\n');
                String m = message == null ? "" : message.toLowerCase(Locale.US);
                if (m.contains("peringatan") || m.contains("gagal") || m.contains("tidak valid")
                        || m.contains("berbeda") || m.contains("tidak ada")) {
                    warn[0] = true;
                }
            }
        };
        analyzeInternal(scsi, out);
        String summary = buildSummary(scsi, detail.toString(), warn[0]);
        return new Result(summary, detail.toString(), warn[0]);
    }

    private static String buildSummary(UsbScsi scsi, String detail, boolean hasWarning) {
        String cap = (scsi.capacityBytes() / (1024L * 1024L)) + " MiB";
        String fs = "filesystem tidak dikenali";
        String[] lines = detail.split("\n");
        for (String line : lines) {
            if (line == null) continue;
            String t = line.trim();
            if (t.startsWith("Tipe layout: superfloppy / volume langsung (")) {
                fs = t.substring("Tipe layout: superfloppy / volume langsung (".length()).replace(")", "");
                break;
            }
            if (t.contains("tabel partisi GPT")) {
                fs = "GPT (detail belum didukung)";
                break;
            }
            if (t.startsWith("Boot sector partisi: ") && !t.contains("tidak dikenali")) {
                fs = t.substring("Boot sector partisi: ".length()).trim();
                break;
            }
        }
        return cap + " · " + fs + (hasWarning ? " · ada peringatan" : " · OK");
    }

    private static void analyzeInternal(UsbScsi scsi, Logger logger) throws Exception {
        if (scsi == null) throw new IllegalArgumentException("SCSI null");
        int bs = (int) Math.max(512, scsi.blockSize());
        byte[] sector0 = read(scsi, 0, bs);

        logger.log("=== ANALISIS USB (READ-ONLY) ===");
        logger.log("Kapasitas: " + scsi.capacityBytes() + " byte (" + (scsi.capacityBytes() / (1024L * 1024L)) + " MiB)");
        logger.log("Block size: " + bs + " byte");
        logger.log("Jumlah block: " + scsi.blockCount());
        try { logger.log("INQUIRY: " + scsi.inquiry()); } catch (Throwable t) { logger.log("INQUIRY gagal: " + t); }
        try {
            boolean wp = scsi.isWriteProtected();
            if (wp) {
                logger.log("Peringatan: flashdisk write-protected (read-only).");
            } else {
                logger.log("Write protect: tidak (flashdisk bisa ditulis).");
            }
        } catch (Throwable t) {
            logger.log("Write protect: info diabaikan (" + t.getMessage() + ")");
        }

        boolean hasMbrSig = bs >= 512 && (sector0[510] & 0xff) == 0x55 && (sector0[511] & 0xff) == 0xAA;
        String direct = identifyFs(sector0);
        if (direct != null) {
            logger.log("Tipe layout: superfloppy / volume langsung (" + direct + ")");
            analyzeFs(scsi, sector0, 0, bs, direct, logger);
            logger.log("=== ANALISIS SELESAI ===");
            return;
        }

        logger.log("Signature MBR 55AA: " + (hasMbrSig ? "OK" : "TIDAK ADA"));
        if (!hasMbrSig) {
            logger.log("Peringatan: sektor 0 tidak memiliki signature MBR. Device mungkin kosong/corrupt/superfloppy tidak dikenal.");
            dumpBootHint(sector0, logger);
            logger.log("=== ANALISIS SELESAI ===");
            return;
        }

        int partCount = 0;
        for (int i = 0; i < 4; i++) {
            int off = 446 + i * 16;
            int status = sector0[off] & 0xff;
            int type = sector0[off + 4] & 0xff;
            long lbaStart = le32(sector0, off + 8);
            long lbaSize = le32(sector0, off + 12);
            if (type == 0 && lbaStart == 0 && lbaSize == 0) continue;
            partCount++;
            logger.log("Partisi " + (i + 1) + ": status=0x" + hex2(status)
                    + ", type=0x" + hex2(type) + " (" + mbrTypeName(type) + ")"
                    + ", LBA start=" + lbaStart
                    + ", sectors=" + lbaSize
                    + ", size=" + (lbaSize * bs / (1024L * 1024L)) + " MiB");
            if (type == 0xEE) {
                logger.log("  Peringatan: tabel partisi GPT (protektif) terdeteksi; detail GPT belum dianalisis.");
                continue;
            }
            if (lbaStart == 0 || lbaSize == 0) {
                logger.log("  Peringatan: entri partisi kosong/tidak valid.");
                continue;
            }
            if (lbaStart + lbaSize > scsi.blockCount()) {
                logger.log("  Peringatan: partisi melewati akhir disk.");
            }
            byte[] boot = read(scsi, lbaStart, bs);
            String fs = identifyFs(boot);
            logger.log("  Boot sector partisi: " + (fs == null ? "tidak dikenali" : fs));
            if (fs != null) analyzeFs(scsi, boot, lbaStart, bs, fs, logger);
            if (type == 0x0B || type == 0x0C) {
                checkFat32Backup(boot, scsi, lbaStart, bs, logger);
            }
        }
        if (partCount == 0) logger.log("Tidak ada entri partisi MBR.");
        logger.log("=== ANALISIS SELESAI ===");
    }

    private static void analyzeFs(UsbScsi scsi, byte[] boot, long partLba, int bs, String fs, Logger logger) {
        if (fs.startsWith("FAT32")) analyzeFat32(scsi, boot, partLba, bs, logger);
        else if (fs.startsWith("exFAT")) analyzeExfat(boot, bs, logger);
        else if (fs.startsWith("NTFS")) logger.log("  NTFS: analisis detail belum diimplementasikan (read-only aman).");
    }

    private static void analyzeFat32(UsbScsi scsi, byte[] b, long partLba, int bs, Logger logger) {
        try {
            int bytesPerSector = (int) le16(b, 11);
            int spc = b[13] & 0xff;
            int reserved = (int) le16(b, 14);
            int fats = b[16] & 0xff;
            long totalSectors16 = le16(b, 19) & 0xffffL;
            long totalSectors32 = le32(b, 32);
            long totalSectors = totalSectors16 != 0 ? totalSectors16 : totalSectors32;
            long fatSize = le32(b, 36);
            long rootCluster = le32(b, 44);
            int fsInfo = (int) le16(b, 48);
            int backupBoot = (int) le16(b, 50);
            String label = ascii(b, 71, 11).trim();
            String fsType = ascii(b, 82, 8).trim();

            long dataSectors = totalSectors - reserved - (long) fats * fatSize;
            long clusterCount = spc > 0 ? dataSectors / spc : 0;
            long clusterBytes = (long) spc * bytesPerSector;

            logger.log("  FAT32 BPB: bytes/sector=" + bytesPerSector + ", sectors/cluster=" + spc
                    + " (" + (clusterBytes / 1024) + " KiB/cluster)");
            logger.log("  Reserved=" + reserved + ", FATs=" + fats + ", FAT size=" + fatSize + " sectors");
            logger.log("  Total sectors=" + totalSectors + ", data sectors=" + dataSectors + ", clusters=" + clusterCount);
            logger.log("  Root cluster=" + rootCluster + ", FSInfo sector=" + fsInfo + ", backup boot=" + backupBoot);
            logger.log("  Label='" + label + "', FS type='" + fsType + "'");

            if (bytesPerSector != bs) logger.log("  Peringatan: bytes/sector BPB (" + bytesPerSector + ") berbeda dari block device (" + bs + ").");
            if (clusterCount < 65525) logger.log("  Peringatan: cluster count < 65525; ini biasanya bukan FAT32 murni.");
            if (clusterBytes > 32 * 1024) logger.log("  Peringatan: cluster besar; normal tapi kurang efisien untuk file kecil.");

            // FSInfo free count
            if (fsInfo > 0 && fsInfo < reserved) {
                byte[] fsi = read(scsi, partLba + fsInfo, bs);
                if (le32(fsi, 0) == 0x41615252L && le32(fsi, 484) == 0x61417272L && le16(fsi, 510) == 0xAA55) {
                    long free = le32(fsi, 488);
                    long next = le32(fsi, 492);
                    logger.log("  FSInfo: free clusters=" + (free == 0xFFFFFFFFL ? "tidak diketahui" : String.valueOf(free))
                            + ", next free=" + (next == 0xFFFFFFFFL ? "tidak diketahui" : String.valueOf(next)));
                    if (free != 0xFFFFFFFFL) {
                        long freeBytes = free * clusterBytes;
                        logger.log("  Perkiraan ruang kosong: " + (freeBytes / (1024L * 1024L)) + " MiB");
                    }
                } else {
                    logger.log("  Peringatan: FSInfo signature tidak valid.");
                }
            }

            long fat1Lba = partLba + reserved;
            byte[] fatSec = read(scsi, fat1Lba, bs);
            long eoc = le32(fatSec, 8) & 0x0FFFFFFFL;
            logger.log("  FAT[0]=0x" + Long.toHexString(le32(fatSec, 0)) + ", FAT[1]=0x" + Long.toHexString(le32(fatSec, 4))
                    + ", FAT[2/root]=0x" + Long.toHexString(eoc));
            logger.log("  Catatan: FAT32 punya batas file < 4 GiB per file; untuk OPL bisa pakai mode split USBExtreme.");
        } catch (Throwable t) {
            logger.log("  Gagal analisis FAT32: " + t);
        }
    }

    private static void checkFat32Backup(byte[] boot, UsbScsi scsi, long partLba, int bs, Logger logger) {
        try {
            int backupBoot = (int) le16(boot, 50);
            int reserved = (int) le16(boot, 14);
            if (backupBoot <= 0 || backupBoot >= reserved) return;
            byte[] backup = read(scsi, partLba + backupBoot, bs);
            boolean same = Arrays.equals(boot, backup);
            logger.log("  Backup boot sector: " + (same ? "sama dengan boot utama" : "BERBEDA dari boot utama"));
        } catch (Throwable t) {
            logger.log("  Gagal cek backup boot: " + t);
        }
    }

    private static void analyzeExfat(byte[] b, int bs, Logger logger) {
        try {
            long volLen = le64(b, 72);
            long fatOffset = le32(b, 80);
            long fatLength = le32(b, 84);
            long clusterHeapOffset = le32(b, 88);
            long clusterCount = le32(b, 92);
            long rootCluster = le32(b, 96);
            int volFlags = (int) le16(b, 106);
            int sectorShift = b[108] & 0xff;
            int spcShift = b[109] & 0xff;
            int fatCount = b[110] & 0xff;
            long bytesPerSector = 1L << sectorShift;
            long spc = 1L << spcShift;
            long clusterBytes = bytesPerSector * spc;
            logger.log("  exFAT: sectorShift=" + sectorShift + " (" + bytesPerSector + " B), spcShift=" + spcShift
                    + " (" + spc + " sectors, " + (clusterBytes / 1024) + " KiB/cluster)");
            logger.log("  Volume sectors=" + volLen + ", FAT offset=" + fatOffset + ", FAT len=" + fatLength
                    + ", heap offset=" + clusterHeapOffset + ", clusters=" + clusterCount);
            logger.log("  Root cluster=" + rootCluster + ", FATs=" + fatCount + ", volume flags=0x" + Integer.toHexString(volFlags));
            if ((volFlags & 0x0001) != 0) logger.log("  Peringatan: volume ditandai ActiveFat kedua.");
            if ((volFlags & 0x0002) != 0) logger.log("  Peringatan: volume ditandai dirty (VolumeDirty).");
            if ((volFlags & 0x0004) != 0) logger.log("  Peringatan: MediaFailure flag aktif.");
            if ((volFlags & 0x0008) != 0) logger.log("  Peringatan: ClearToZero flag aktif.");
            logger.log("  Catatan: exFAT cocok untuk ISO >4 GiB tanpa split.");
        } catch (Throwable t) {
            logger.log("  Gagal analisis exFAT: " + t);
        }
    }

    private static String identifyFs(byte[] b) {
        if (b.length < 512) return null;
        if (matches(b, 3, "EXFAT   ")) return "exFAT";
        if (matches(b, 3, "NTFS    ")) return "NTFS";
        if (matches(b, 82, "FAT32   ")) return "FAT32";
        if (matches(b, 54, "FAT16   ") || matches(b, 54, "FAT12   ")) return "FAT16/12";
        return null;
    }

    private static void dumpBootHint(byte[] b, Logger logger) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(16, b.length); i++) sb.append(hex2(b[i] & 0xff)).append(' ');
        logger.log("  16 byte awal sektor 0: " + sb.toString().trim());
    }

    private static byte[] read(UsbScsi scsi, long lba, int bs) throws Exception {
        byte[] buf = new byte[bs];
        scsi.read(lba, 1, buf);
        return buf;
    }

    private static boolean matches(byte[] b, int off, String s) {
        if (off + s.length() > b.length) return false;
        for (int i = 0; i < s.length(); i++) if (b[off + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    private static long le16(byte[] b, int off) {
        return (b[off] & 0xffL) | ((b[off + 1] & 0xffL) << 8);
    }

    private static long le32(byte[] b, int off) {
        return (b[off] & 0xffL) | ((b[off + 1] & 0xffL) << 8) | ((b[off + 2] & 0xffL) << 16) | ((b[off + 3] & 0xffL) << 24);
    }

    private static long le64(byte[] b, int off) {
        return le32(b, off) | (le32(b, off + 4) << 32);
    }

    private static String ascii(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len && off + i < b.length; i++) {
            int c = b[off + i] & 0xff;
            if (c >= 32 && c < 127) sb.append((char) c);
        }
        return sb.toString();
    }

    private static String hex2(int v) { return String.format(Locale.US, "%02X", v & 0xff); }

    private static String mbrTypeName(int type) {
        switch (type) {
            case 0x00: return "kosong";
            case 0x07: return "NTFS/exFAT/HPFS";
            case 0x0B: return "FAT32 CHS";
            case 0x0C: return "FAT32 LBA";
            case 0x0E: return "FAT16 LBA";
            case 0x83: return "Linux";
            case 0x82: return "Linux swap";
            case 0xEE: return "GPT protective";
            default: return "lainnya";
        }
    }
}
