package com.example.ps2chdtool;

import java.util.Arrays;

/**
 * Formatter FAT32 minimal yang menulis langsung ke block device USB SCSI.
 * Tanpa root: semua I/O lewat UsbScsi.BlockDevice (bulkTransfer SCSI).
 *
 * Tata letak yang dibuat:
 *  - MBR di LBA 0, satu partisi primer aktif tipe 0x0C mulai LBA 2048 (1 MiB)
 *  - Boot sector + FSInfo + backup di 32 sektor pertama partisi
 *  - Dua FAT (FAT1 dan FAT2)
 *  - Cluster 2 = root directory berisi volume label PS2CHD
 */
public final class Fat32Formatter {

    public interface Progress {
        void log(String message);
        void progress(int percent);
    }

    private static final int SECTOR = 512;
    private static final long PART_START = 2048L;       // 1 MiB
    private static final int RESERVED_SECTORS = 32;
    private static final int NUM_FATS = 2;
    private static final long ROOT_CLUSTER = 2L;
    private static final int FSINFO_SECTOR = 1;
    private static final int BACKUP_BOOT_SECTOR = 6;

    private Fat32Formatter() {
    }

    public static void format(UsbScsi.BlockDevice dev, Progress progress) {
        if (dev == null) {
            throw new IllegalArgumentException("BlockDevice null");
        }
        if (dev.blockSize() != SECTOR) {
            throw new IllegalArgumentException(
                    "Block size harus 512 byte, dapat " + dev.blockSize());
        }

        long totalSectors = dev.blockCount();
        if (totalSectors <= PART_START + 65536L) {
            throw new IllegalArgumentException(
                    "Kapasitas terlalu kecil untuk FAT32");
        }
        long partSectors = totalSectors - PART_START;
        if (partSectors > 0xFFFFFFFFL) {
            throw new IllegalArgumentException(
                    "Partisi melebihi batas FAT32 (total sectors 32-bit)");
        }

        int sectorsPerCluster = chooseSectorsPerCluster(partSectors * SECTOR);

        long fatSectors = 1L;
        long dataSectors = 0L;
        long clusterCount = 0L;
        for (int i = 0; i < 32; i++) {
            dataSectors = partSectors - RESERVED_SECTORS - NUM_FATS * fatSectors;
            if (dataSectors <= 0) {
                throw new IllegalStateException("Data area tidak valid");
            }
            clusterCount = dataSectors / sectorsPerCluster;
            long needed = ceilDiv((clusterCount + 2L) * 4L, SECTOR);
            if (needed == fatSectors) {
                break;
            }
            fatSectors = needed;
        }

        if (clusterCount < 1 || clusterCount > 0x0FFFFFF5L) {
            throw new IllegalStateException(
                    "Jumlah cluster FAT32 tidak valid: " + clusterCount);
        }
        if (fatSectors > Integer.MAX_VALUE / SECTOR) {
            throw new IllegalStateException("FAT terlalu besar untuk dialokasikan: "
                    + fatSectors + " sektor");
        }

        long fat1Lba = PART_START + RESERVED_SECTORS;
        long fat2Lba = fat1Lba + fatSectors;
        long dataStartPart = RESERVED_SECTORS + NUM_FATS * fatSectors;
        long dataStartLba = PART_START + dataStartPart;
        long freeClusters = clusterCount - 1L; // cluster 2 dipakai root dir

        progress.log("Kapasitas: " + (totalSectors * SECTOR) + " byte");
        progress.log("Partisi: LBA " + PART_START + " - " + (totalSectors - 1L));
        progress.log("Cluster size: " + (sectorsPerCluster * SECTOR) + " byte ("
                + sectorsPerCluster + " sektor/cluster)");
        progress.log("Jumlah cluster: " + clusterCount + ", free: " + freeClusters);
        progress.log("FAT: " + fatSectors + " sektor x " + NUM_FATS
                + ", data mulai LBA " + dataStartLba);

        // 1. Bersihkan area MBR (1 MiB) lalu tulis MBR satu partisi.
        progress.log("Menghapus area MBR dan metadata lama (1 MiB)...");
        writeZeroes(dev, 0L, PART_START);
        byte[] mbr = new byte[SECTOR];
        buildMbr(mbr, partSectors);
        writeBlocks(dev, 0L, mbr, progress, 2, 4);
        progress.log("MBR ditulis (partisi aktif tipe 0x0C)");
        progress.progress(5);

        // 2. Reserved region: boot, FSInfo, backup boot, backup FSInfo.
        long volumeSerial = System.currentTimeMillis() & 0xFFFFFFFFL;
        byte[] boot = buildBootSector(
                partSectors, fatSectors, sectorsPerCluster, volumeSerial);
        byte[] fsinfo = buildFsInfo(freeClusters);

        byte[] reserved = new byte[RESERVED_SECTORS * SECTOR];
        System.arraycopy(boot, 0, reserved, 0, SECTOR);
        System.arraycopy(fsinfo, 0, reserved, FSINFO_SECTOR * SECTOR, SECTOR);
        System.arraycopy(boot, 0, reserved, BACKUP_BOOT_SECTOR * SECTOR, SECTOR);
        System.arraycopy(fsinfo, 0, reserved,
                (BACKUP_BOOT_SECTOR + 1) * SECTOR, SECTOR);
        writeBlocks(dev, PART_START, reserved, progress, 5, 10);
        progress.log("Boot sector + FSInfo + backup ditulis");

        // 3. Dua FAT. Tulis dengan cara nol-kan area lalu isi 3 entri pertama,
        // supaya tidak perlu mengalokasikan array sebesar FAT di memori
        // (FAT untuk flashdisk besar bisa ratusan MiB dan memicu OOM).
        byte[] fatHead = new byte[SECTOR];
        putLE32(fatHead, 0, 0x0FFFFFF8L);  // FAT[0]: media descriptor
        putLE32(fatHead, 4, 0x0FFFFFFFL);  // FAT[1]: reserved
        putLE32(fatHead, 8, 0x0FFFFFFFL);  // FAT[2]: root cluster, end of chain
        progress.log("Menulis FAT1/FAT2, ini bisa memakan waktu...");
        writeZeroes(dev, fat1Lba, fatSectors, progress, 10, 40);
        writeZeroes(dev, fat2Lba, fatSectors, progress, 40, 70);
        writeBlocks(dev, fat1Lba, fatHead, null, 0, 0);
        writeBlocks(dev, fat2Lba, fatHead, null, 0, 0);
        progress.log("FAT1 dan FAT2 ditulis");

        // 4. Root directory: volume label saja.
        byte[] root = new byte[sectorsPerCluster * SECTOR];
        copyAscii(root, 0, "PS2CHD     "); // tepat 11 karakter
        root[11] = (byte) 0x08;          // attribute: volume label
        writeBlocks(dev, dataStartLba, root, progress, 70, 85);
        progress.log("Root directory ditulis (label PS2CHD)");

        // 5. Pastikan cache flashdisk benar-benar ditulis.
        try {
            if (dev.flush()) {
                progress.log("Cache USB disinkronkan.");
            } else {
                progress.log("Flashdisk tidak mendukung flush; data sudah ditulis langsung.");
            }
        } catch (Throwable t) {
            progress.log("Peringatan: sinkronisasi cache gagal: " + t.getMessage());
        }
        progress.progress(95);

        // 6. Verifikasi boot sector.
        byte[] check = new byte[SECTOR];
        dev.read(PART_START, 1, check);
        boolean same = Arrays.equals(boot, check);
        progress.log("Verifikasi boot sector: " + (same ? "OK" : "GAGAL"));
        if (!same) {
            throw new IllegalStateException(
                    "Boot sector tidak cocok saat dibaca ulang");
        }
        progress.progress(100);
    }

    private static int chooseSectorsPerCluster(long bytes) {
        if (bytes < 64L * 1024L * 1024L) {
            return 1;   // 512 B
        }
        if (bytes < 512L * 1024L * 1024L) {
            return 4;   // 2 KiB
        }
        if (bytes < 8L * 1024L * 1024L * 1024L) {
            return 8;   // 4 KiB
        }
        if (bytes < 16L * 1024L * 1024L * 1024L) {
            return 16;  // 8 KiB
        }
        if (bytes < 32L * 1024L * 1024L * 1024L) {
            return 32;  // 16 KiB
        }
        return 64;      // 32 KiB
    }

    private static long ceilDiv(long value, long divider) {
        return (value + divider - 1L) / divider;
    }

    private static void buildMbr(byte[] mbr, long partSectors) {
        int p = 446;
        mbr[p] = (byte) 0x80;                 // bootable
        mbr[p + 1] = 0x00;                    // CHS start
        mbr[p + 2] = 0x01;
        mbr[p + 3] = 0x00;
        mbr[p + 4] = 0x0C;                    // FAT32 LBA
        mbr[p + 5] = (byte) 0xFE;             // CHS end (dummy)
        mbr[p + 6] = (byte) 0xFF;
        mbr[p + 7] = (byte) 0xFF;
        putLE32(mbr, p + 8, PART_START);
        putLE32(mbr, p + 12, partSectors);
        mbr[510] = 0x55;
        mbr[511] = (byte) 0xAA;
    }

    private static byte[] buildBootSector(
            long partSectors, long fatSectors, int sectorsPerCluster, long volumeSerial) {
        byte[] b = new byte[SECTOR];

        b[0] = (byte) 0xEB;
        b[1] = (byte) 0x58;
        b[2] = (byte) 0x90;
        copyAscii(b, 3, "MSDOS5.0");

        putLE16(b, 0x0B, SECTOR);                    // bytes per sector
        b[0x0D] = (byte) sectorsPerCluster;          // sectors per cluster
        putLE16(b, 0x0E, RESERVED_SECTORS);          // reserved sectors
        b[0x10] = (byte) NUM_FATS;                   // number of FATs
        putLE16(b, 0x11, 0);                         // root entries (FAT32 = 0)
        putLE16(b, 0x13, 0);                         // total sectors 16 (unused)
        b[0x15] = (byte) 0xF8;                       // media descriptor
        putLE16(b, 0x16, 0);                         // FAT size 16 (unused)
        putLE16(b, 0x18, 63);                        // sectors per track
        putLE16(b, 0x1A, 255);                       // number of heads
        putLE32(b, 0x1C, PART_START);                // hidden sectors
        putLE32(b, 0x20, partSectors);               // total sectors 32
        putLE32(b, 0x24, fatSectors);                // FAT size 32
        putLE16(b, 0x28, 0);                         // extended flags
        putLE16(b, 0x2A, 0);                         // filesystem version
        putLE32(b, 0x2C, ROOT_CLUSTER);              // root cluster
        putLE16(b, 0x30, FSINFO_SECTOR);             // FSInfo sector
        putLE16(b, 0x32, BACKUP_BOOT_SECTOR);        // backup boot sector

        b[0x40] = (byte) 0x80;                       // drive number
        b[0x42] = (byte) 0x29;                       // boot signature
        putLE32(b, 0x43, volumeSerial);
        copyAscii(b, 0x47, "PS2CHD     ");          // 11 byte label (sama dengan root)
        copyAscii(b, 0x52, "FAT32   ");              // 8 byte fs type

        b[510] = 0x55;
        b[511] = (byte) 0xAA;
        return b;
    }

    private static byte[] buildFsInfo(long freeClusters) {
        byte[] f = new byte[SECTOR];
        putLE32(f, 0x000, 0x41615252L);              // "RRaA"
        putLE32(f, 0x1E4, 0x61417272L);              // "rrAa" (offset 484)
        putLE32(f, 0x1E8, freeClusters);             // free cluster count (offset 488)
        putLE32(f, 0x1EC, 3L);                       // next free cluster (offset 492)
        f[510] = 0x55;
        f[511] = (byte) 0xAA;
        return f;
    }

    private static void writeZeroes(UsbScsi.BlockDevice dev, long lba, long sectors) {
        byte[] zeros = new byte[256 * SECTOR]; // 128 KiB per write
        Arrays.fill(zeros, (byte) 0);
        long done = 0;
        while (done < sectors) {
            int blocks = (int) Math.min(zeros.length / SECTOR, sectors - done);
            dev.write(lba + done, blocks, zeros);
            done += blocks;
        }
    }

    /** Sama seperti writeZeroes, tetapi melaporkan progres ke UI. */
    private static void writeZeroes(UsbScsi.BlockDevice dev, long lba, long sectors,
                                    Progress progress, int fromPercent, int toPercent) {
        byte[] zeros = new byte[256 * SECTOR]; // 128 KiB per write
        Arrays.fill(zeros, (byte) 0);
        final int blocksPerChunk = zeros.length / SECTOR;
        final long totalChunks = (sectors + blocksPerChunk - 1L) / blocksPerChunk;
        long done = 0;
        long chunk = 0;
        int lastPercent = -1;
        while (done < sectors) {
            int blocks = (int) Math.min(blocksPerChunk, sectors - done);
            dev.write(lba + done, blocks, zeros);
            done += blocks;
            chunk++;
            if (progress != null && totalChunks > 0) {
                int percent = fromPercent
                        + (int) ((long) (toPercent - fromPercent) * chunk / totalChunks);
                if (percent != lastPercent) {
                    lastPercent = percent;
                    progress.progress(percent);
                }
            }
        }
    }

    private static void writeBlocks(UsbScsi.BlockDevice dev, long lba, byte[] data,
            Progress progress, int fromPercent, int toPercent) {
        final int chunkBytes = 256 * SECTOR; // 128 KiB per perintah SCSI
        int totalChunks = (data.length + chunkBytes - 1) / chunkBytes;
        int lastPercent = -1;
        for (int off = 0, index = 0; off < data.length; off += chunkBytes, index++) {
            int len = Math.min(chunkBytes, data.length - off);
            int blocks = (len + SECTOR - 1) / SECTOR;
            byte[] buf = new byte[blocks * SECTOR];
            System.arraycopy(data, off, buf, 0, len);
            dev.write(lba + off / SECTOR, blocks, buf);
            if (progress != null && totalChunks > 0) {
                int percent = fromPercent
                        + (int) ((long) (toPercent - fromPercent) * (index + 1) / totalChunks);
                if (percent != lastPercent) {
                    lastPercent = percent;
                    progress.progress(percent);
                }
            }
        }
    }

    private static void copyAscii(byte[] dst, int offset, String text) {
        for (int i = 0; i < text.length(); i++) {
            dst[offset + i] = (byte) text.charAt(i);
        }
    }

    private static void putLE16(byte[] b, int off, int value) {
        b[off] = (byte) value;
        b[off + 1] = (byte) (value >>> 8);
    }

    private static void putLE32(byte[] b, int off, long value) {
        b[off] = (byte) value;
        b[off + 1] = (byte) (value >>> 8);
        b[off + 2] = (byte) (value >>> 16);
        b[off + 3] = (byte) (value >>> 24);
    }
}
