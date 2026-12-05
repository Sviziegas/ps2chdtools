package com.example.ps2chdtool;

/**
 * Formatter exFAT minimal yang menulis langsung ke block device USB SCSI.
 * Tanpa root: semua I/O lewat UsbScsi.BlockDevice (bulkTransfer SCSI).
 *
 * Implementasi mengikuti tata letak mkfs.exfat (exfatprogs):
 *  - boot region 24 sektor (boot + 8 extended + OEM + reserved + checksum, plus backup)
 *  - FAT di offset 1 MiB, cluster heap di boundary 1 MiB berikutnya
 *  - cluster 2 = allocation bitmap, cluster 3 = upcase table, cluster 4 = root dir
 */
public final class ExfatFormatter {

    public interface Progress {
        void log(String message);
        void progress(int percent);
    }

    private static final int SECTOR = 512;
    private static final long BOUNDARY = 1024L * 1024L;
    private static final int FIRST_CLUSTER = 2;
    private static final int DENTRY_SIZE = 32;
    private static final int ROOT_ENTRIES = 4;

    private ExfatFormatter() {
    }

    public static void format(UsbScsi.BlockDevice dev, byte[] upcase, Progress progress) {
        if (dev == null) {
            throw new IllegalArgumentException("BlockDevice null");
        }
        if (upcase == null || upcase.length < 2 || (upcase.length & 1) != 0) {
            throw new IllegalArgumentException("Upcase table tidak valid");
        }
        if (dev.blockSize() != SECTOR) {
            throw new IllegalArgumentException("Block size harus 512 byte, dapat " + dev.blockSize());
        }

        long totalBytes = dev.blockCount() * dev.blockSize();
        if (totalBytes < 1024L * 1024L) {
            throw new IllegalArgumentException("Kapasitas terlalu kecil untuk exFAT");
        }

        int clusterSize = chooseClusterSize(totalBytes);
        int sectorShift = 9;
        int spcShift = log2(clusterSize / SECTOR);

        progress.log("Kapasitas: " + totalBytes + " byte");
        progress.log("Cluster size: " + clusterSize + " byte (sectorsPerClusterShift=" + spcShift + ")");

        long fatByteOff = roundUp(24L * SECTOR, BOUNDARY);
        long maxClusters = (totalBytes - fatByteOff - 8L - 1L) / (clusterSize + 4L) + 1L;
        long fatByteLen = roundUp((maxClusters + 2L) * 4L, SECTOR);
        long cluByteOff = roundUp(fatByteOff + fatByteLen, BOUNDARY);
        long totalClusters = (totalBytes - cluByteOff) / clusterSize;

        if (totalClusters <= FIRST_CLUSTER || totalClusters >= 0xFFFFFFF5L) {
            throw new IllegalStateException("Jumlah cluster tidak valid: " + totalClusters);
        }

        long bitmapByteLen = (totalClusters + 7L) / 8L;
        long bitmapClusters = ceilDiv(bitmapByteLen, clusterSize);
        long utStartCluster = FIRST_CLUSTER + bitmapClusters;
        long utClusters = ceilDiv(upcase.length, clusterSize);
        long rootStartCluster = utStartCluster + utClusters;
        long rootByteLen = ROOT_ENTRIES * DENTRY_SIZE;
        long rootClusters = ceilDiv(rootByteLen, clusterSize);
        long usedClusters = rootStartCluster + rootClusters - FIRST_CLUSTER;

        // Batas aman memori: bitmap dan tabel root dibuat sebagai array byte.
        // FAT kini ditulis dengan cara dinolkan bertahap, jadi tidak dibatasi.
        // Tolak volume yang butuh bitmap sangat besar daripada kehabisan memori
        // di tengah format (bisa merusak isi flashdisk).
        final long MAX_TABLE_BYTES = 256L * 1024L * 1024L;
        if (bitmapByteLen > MAX_TABLE_BYTES) {
            throw new IllegalStateException("Volume terlalu besar untuk formatter ini: "
                    + "bitmap " + (bitmapByteLen / (1024L * 1024L)) + " MiB.");
        }
        if (bitmapClusters * clusterSize > Integer.MAX_VALUE - 8L
                || utClusters * clusterSize > Integer.MAX_VALUE - 8L
                || rootClusters * clusterSize > Integer.MAX_VALUE - 8L
                || roundUp((rootStartCluster + rootClusters) * 4L, SECTOR)
                        > Integer.MAX_VALUE - 8L) {
            throw new IllegalStateException("Ukuran tabel melebihi batas aman.");
        }

        progress.log("FAT offset: sektor " + (fatByteOff / SECTOR)
                + ", panjang " + (fatByteLen / SECTOR) + " sektor");
        progress.log("Cluster heap offset: sektor " + (cluByteOff / SECTOR));
        progress.log("Jumlah cluster: " + totalClusters + ", terpakai: " + usedClusters);
        progress.log("Bitmap cluster=" + FIRST_CLUSTER
                + ", upcase cluster=" + utStartCluster
                + ", root cluster=" + rootStartCluster);

        int upcaseChecksum = checksum(upcase, false, 0);
        progress.log("Upcase checksum=0x" + Integer.toHexString(upcaseChecksum));

        // 1. Boot region (sektor 0..23)
        byte[] bootRegion = buildBootRegion(
                progress,
                totalBytes / SECTOR,
                fatByteOff / SECTOR,
                fatByteLen / SECTOR,
                cluByteOff / SECTOR,
                totalClusters,
                rootStartCluster,
                sectorShift,
                spcShift);
        writeBlocks(dev, 0L, bootRegion, progress, 2, 10);
        progress.log("Boot region + backup ditulis (24 sektor)");

        // 2. FAT. Nol-kan seluruh area lalu isi rantai untuk bitmap/upcase/root.
        // Rantai hanya memakai sedikit entri di awal, jadi tidak perlu
        // mengalokasikan array sebesar FAT (bisa ratusan MiB untuk disk besar).
        progress.log("Menulis FAT (" + (fatByteLen / 1024) + " KiB), ini bisa memakan waktu...");
        writeZeroes(dev, fatByteOff / SECTOR, fatByteLen / SECTOR, progress, 10, 62);
        long fatHeadEntries = rootStartCluster + rootClusters;
        int fatHeadBytes = (int) roundUp(fatHeadEntries * 4L, SECTOR);
        byte[] fatHead = new byte[fatHeadBytes];
        putLE32(fatHead, 0, 0xFFFFFFF8);              // media descriptor
        putLE32(fatHead, 4, 0xFFFFFFFF);              // reserved
        writeChain(fatHead, FIRST_CLUSTER, bitmapClusters);
        writeChain(fatHead, utStartCluster, utClusters);
        writeChain(fatHead, rootStartCluster, rootClusters);
        writeBlocks(dev, fatByteOff / SECTOR, fatHead, progress, 62, 65);
        progress.log("FAT ditulis");

        // 3. Allocation bitmap
        byte[] bitmapArea = new byte[(int) (bitmapClusters * clusterSize)];
        for (long i = 0; i < usedClusters; i++) {
            bitmapArea[(int) (i / 8L)] |= (byte) (1 << (i % 8L));
        }
        writeBlocks(dev, cluByteOff / SECTOR, bitmapArea, progress, 65, 75);
        progress.log("Allocation bitmap ditulis");

        // 4. Upcase table
        byte[] upcaseArea = new byte[(int) (utClusters * clusterSize)];
        System.arraycopy(upcase, 0, upcaseArea, 0, upcase.length);
        writeBlocks(dev, (cluByteOff / SECTOR) + bitmapClusters * (clusterSize / SECTOR), upcaseArea, progress, 75, 85);
        progress.log("Upcase table ditulis");

        // 5. Root directory
        byte[] root = new byte[(int) (rootClusters * clusterSize)];
        buildRootEntries(root, bitmapByteLen, upcaseChecksum, utStartCluster, upcase.length);
        long rootLba = (cluByteOff / SECTOR)
                + (bitmapClusters + utClusters) * (clusterSize / SECTOR);
        writeBlocks(dev, rootLba, root, progress, 85, 92);
        progress.log("Root directory ditulis");

        // 6. Pastikan cache flashdisk benar-benar ditulis.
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

        // 7. Verifikasi cepat boot sektor
        byte[] check = new byte[SECTOR];
        dev.read(0L, 1, check);
        boolean same = true;
        for (int i = 0; i < SECTOR; i++) {
            if (check[i] != bootRegion[i]) {
                same = false;
                break;
            }
        }
        progress.log("Verifikasi boot sector: " + (same ? "OK" : "GAGAL"));
        if (!same) {
            throw new IllegalStateException("Boot sector tidak cocok saat dibaca ulang");
        }
        progress.progress(100);
    }

    private static int chooseClusterSize(long total) {
        if (total < 7L * 1024L * 1024L) {
            return 512;
        }
        if (total <= 256L * 1024L * 1024L) {
            return 4 * 1024;
        }
        if (total <= 32L * 1024L * 1024L * 1024L) {
            return 32 * 1024;
        }
        return 128 * 1024;
    }

    private static int log2(int value) {
        int result = 0;
        while (value > 1) {
            value >>= 1;
            result++;
        }
        return result;
    }

    private static long roundUp(long value, long alignment) {
        return ((value + alignment - 1L) / alignment) * alignment;
    }

    private static long ceilDiv(long value, long divider) {
        return (value + divider - 1L) / divider;
    }

    private static byte[] buildBootRegion(
            Progress progress,
            long totalSectors,
            long fatOffsetSectors,
            long fatLengthSectors,
            long clusterHeapOffsetSectors,
            long clusterCount,
            long rootCluster,
            int sectorShift,
            int spcShift) {

        byte[] region = new byte[24 * SECTOR];

        byte[] boot = new byte[SECTOR];
        boot[0] = (byte) 0xEB;
        boot[1] = (byte) 0x76;
        boot[2] = (byte) 0x90;
        copyAscii(boot, 3, "EXFAT   ");

        putLE64(boot, 0x40, 0L);                          // volume offset
        putLE64(boot, 0x48, totalSectors);                // volume length
        putLE32(boot, 0x50, fatOffsetSectors);
        putLE32(boot, 0x54, fatLengthSectors);
        putLE32(boot, 0x58, clusterHeapOffsetSectors);
        putLE32(boot, 0x5C, clusterCount);
        putLE32(boot, 0x60, rootCluster);
        putLE32(boot, 0x64, System.currentTimeMillis()); // volume serial
        boot[0x68] = 0;                                   // minor revision
        boot[0x69] = 1;                                   // major revision
        putLE16(boot, 0x6A, 0);                           // volume flags
        boot[0x6C] = (byte) sectorShift;
        boot[0x6D] = (byte) spcShift;
        boot[0x6E] = 1;                                   // satu FAT
        boot[0x6F] = (byte) 0x80;                         // drive select
        boot[0x70] = (byte) 0xFF;                         // percent in use
        boot[510] = 0x55;
        boot[511] = (byte) 0xAA;

        int cs = checksum(boot, true, 0);

        byte[] ext = new byte[SECTOR];
        ext[510] = 0x55;
        ext[511] = (byte) 0xAA;
        for (int i = 0; i < 8; i++) {
            cs = checksum(ext, false, cs);
        }

        byte[] zero = new byte[SECTOR];
        cs = checksum(zero, false, cs); // OEM sector
        cs = checksum(zero, false, cs); // reserved sector

        progress.log("Boot region checksum=0x" + Integer.toHexString(cs));
        byte[] checksumSector = new byte[SECTOR];
        for (int off = 0; off < SECTOR; off += 4) {
            putLE32(checksumSector, off, cs);
        }

        System.arraycopy(boot, 0, region, 0, SECTOR);
        for (int i = 0; i < 8; i++) {
            System.arraycopy(ext, 0, region, (1 + i) * SECTOR, SECTOR);
        }
        System.arraycopy(zero, 0, region, 9 * SECTOR, SECTOR);
        System.arraycopy(zero, 0, region, 10 * SECTOR, SECTOR);
        System.arraycopy(checksumSector, 0, region, 11 * SECTOR, SECTOR);

        // Backup boot region di sektor 12..23 identik
        System.arraycopy(region, 0, region, 12 * SECTOR, 12 * SECTOR);
        return region;
    }

    private static void buildRootEntries(
            byte[] root,
            long bitmapByteLen,
            int upcaseChecksum,
            long utStartCluster,
            long utByteLen) {

        String labelText = "PS2CHD";
        byte[] label = new byte[labelText.length() * 2];
        for (int i = 0; i < labelText.length(); i++) {
            label[i * 2] = (byte) labelText.charAt(i);
            label[i * 2 + 1] = 0;
        }

        // Entri 0: volume label (0x83)
        root[0] = (byte) 0x83;
        root[1] = (byte) (label.length / 2);
        System.arraycopy(label, 0, root, 2, label.length);

        // Entri 1: reserved volume GUID (0x20 = 0xA0 & ~0x80)
        root[DENTRY_SIZE] = (byte) 0x20;

        // Entri 2: allocation bitmap (0x81)
        int b = 2 * DENTRY_SIZE;
        root[b] = (byte) 0x81;
        putLE32(root, b + 20, FIRST_CLUSTER);
        putLE64(root, b + 24, bitmapByteLen);

        // Entri 3: up-case table (0x82)
        int u = 3 * DENTRY_SIZE;
        root[u] = (byte) 0x82;
        putLE32(root, u + 4, upcaseChecksum);
        putLE32(root, u + 20, utStartCluster);
        putLE64(root, u + 24, utByteLen);
    }

    private static int checksum(byte[] data, boolean isBootSector, int initial) {
        int cs = initial;
        for (int i = 0; i < data.length; i++) {
            if (isBootSector && (i == 106 || i == 107 || i == 112)) {
                continue;
            }
            cs = ((cs & 1) << 31) + (cs >>> 1) + (data[i] & 0xFF);
        }
        return cs;
    }

    private static void copyAscii(byte[] dst, int offset, String text) {
        for (int i = 0; i < text.length(); i++) {
            dst[offset + i] = (byte) text.charAt(i);
        }
    }

    /** Nol-kan sejumlah sektor dengan progres, tanpa array sebesar area. */
    private static void writeZeroes(UsbScsi.BlockDevice dev, long lba, long sectors,
            Progress progress, int fromPercent, int toPercent) {
        final int blocksPerChunk = 256; // 128 KiB
        byte[] zeros = new byte[blocksPerChunk * SECTOR];
        final long totalChunks = (sectors + blocksPerChunk - 1L) / blocksPerChunk;
        long done = 0;
        long chunk = 0;
        int lastPercent = -1;
        while (done < sectors) {
            int blocks = (int) Math.min((long) blocksPerChunk, sectors - done);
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
            Progress progress, int fromPercent, int toPercent) {        final int chunkBytes = 256 * SECTOR; // 128 KiB per perintah SCSI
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

    private static void writeChain(byte[] fat, long start, long clusters) {
        for (long i = 0; i < clusters; i++) {
            long cluster = start + i;
            long next = (i == clusters - 1L) ? 0xFFFFFFFFL : cluster + 1L;
            putLE32(fat, (int) (cluster * 4L), next);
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

    private static void putLE64(byte[] b, int off, long value) {
        putLE32(b, off, value & 0xFFFFFFFFL);
        putLE32(b, off + 4, value >>> 32);
    }
}
