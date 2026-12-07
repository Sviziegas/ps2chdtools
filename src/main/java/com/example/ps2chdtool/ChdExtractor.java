package com.example.ps2chdtool;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ekstrak CHD kembali ke format yang bisa dipakai emulator/OPL:
 * - CHD DVD  -> satu file .iso
 * - CHD CD 1 track MODE1/2048 -> satu file .iso (identik dengan ISO asli)
 * - CHD CD multi-track / audio -> .bin + .cue
 */
public final class ChdExtractor {

    /**
     * Path virtual yang diubah libfdshim.so menjadi dup(fd). FD sumber
     * ditempatkan di stdin (fd 0), FD tujuan di stderr (fd 2), karena
     * ProcessBuilder Android hanya mewariskan fd 0/1/2 ke proses anak.
     */
    private static final String FD_IN = "/fdsafe/0";
    /**
     * chdman menambahkan ".bin" ke -ob bila path tidak punya titik, jadi
     * sufiks .bin dipakai agar terbaca apa adanya oleh shim.
     */
    private static final String FD_OUT = "/fdsafe/2.bin";
    /**
     * Menandai libfdshim.so bahwa fd 2 adalah file data (bukan stderr).
     * Shim menyimpan fd 2 lalu menggantinya dengan /dev/null; tanpa ini teks
     * progres chdman akan ikut tertulis ke tengah file hasil ekstrak.
     */
    private static final String FD_OUTPUT_ENV = "PS2CHD_FD_OUTPUT";

    /** Serialisasi penggantian fd 0/2 milik aplikasi saat spawn chdman. */
    private static final Object FD_LOCK = new Object();

    private ChdExtractor() {
    }

    public static Uri extract(Context context, Uri chdUri, Uri outputTree,
                              String mediaRelativePath, ChdConverter.Logger logger,
                              ChdConverter.CancelToken token)
            throws Exception {
        if (outputTree == null && mediaRelativePath == null) {
            throw new IOException("Folder output belum dipilih");
        }

        File binary = ChdConverter.prepare(context, logger);
        String chdName = ChdConverter.displayName(context, chdUri);
        if (chdName == null
                || !chdName.toLowerCase(Locale.US).endsWith(".chd")) {
            throw new IOException("Bukan file .chd: " + chdName);
        }

        long chdSize = ChdConverter.fileSize(context, chdUri);
        String base = baseName(chdName);
        File work = null;
        FdPath source = null;
        try {
            logger.log("Ekstrak CHD: " + chdName + " (" + (chdSize / (1024L * 1024L))
                    + " MiB)");

            // Cara cepat: berikan file CHD dan output langsung ke chdman lewat
            // /proc/self/fd. Ini menghindari salin CHD ke cache dan salin hasil
            // ekstrak kembali ke folder tujuan (bisa 3x lipat I/O).
            try {
                source = FdPath.openRead(context, chdUri);
                logger.log("Akses langsung ke CHD tersedia (tanpa salin ke cache).");
            } catch (Throwable t) {
                logger.log("Akses langsung tidak tersedia, CHD akan disalin ke cache: " + t);
            }

            ChdHeader.Info info = null;
            if (source != null) {
                try {
                    info = ChdHeader.inspect(source.pfd.getFileDescriptor());
                    logger.log("Jenis CHD: " + info.label());
                } catch (ChdConverter.CancelledException e) {
                    throw e;
                } catch (Throwable t) {
                    logger.log("Deteksi header langsung gagal, memakai chdman info: " + t);
                    try {
                        boolean dvd = detectDvd(binary, source, logger, token);
                        info = dvd ? ChdHeader.Info.dvd(-1) : ChdHeader.Info.cdOther();
                        logger.log("Jenis CHD: " + info.label());
                    } catch (ChdConverter.CancelledException e) {
                        throw e;
                    } catch (Throwable t2) {
                        logger.log("Deteksi CHD langsung gagal, memakai cache: " + t2);
                        source.close();
                        source = null;
                    }
                }
            }

            if (info != null) {
                Uri direct;
                if (info.kind == ChdHeader.DVD) {
                    direct = extractDvdDirect(context, binary, chdUri, outputTree,
                            mediaRelativePath, base, info.expectedBytes, logger, token);
                } else if (info.kind == ChdHeader.CD_ISO) {
                    direct = extractCdIsoDirect(context, binary, chdUri, outputTree,
                            mediaRelativePath, base, info.expectedBytes, logger, token);
                } else {
                    direct = extractCdDirect(context, binary, chdUri, outputTree,
                            mediaRelativePath, base, info.expectedBytes, logger, token);
                }
                if (direct != null) {
                    return direct;
                }

                // Fallback semi-direct: CHD dibaca langsung via FD (tanpa copy CHD),
                // output diekstrak ke file temp nyata (chdman butuh path seekable),
                // lalu hasil disalin ke tujuan MediaStore/SAF.
                logger.log("Ekstrak langsung ke tujuan tidak berhasil (FD tujuan tidak mendukung tulis langsung).");
                logger.log("Fallback: ekstrak ke temp lokal (tanpa salin CHD), lalu salin hasil ke tujuan.");
                Uri semi = extractSemiDirect(context, binary, source, info, outputTree,
                        mediaRelativePath, base, chdSize, logger, token);
                if (semi != null) {
                    return semi;
                }

                // Fallback terakhir: salin CHD ke cache juga (paling boros ruang).
                long avail = context.getCacheDir().getUsableSpace();
                long need = (chdSize > 0 ? chdSize * 2L : 0) + 512L * 1024L * 1024L;
                if (chdSize > 0 && avail > 0 && avail < need) {
                    throw new IOException("Gagal ekstrak. Output tujuan tidak bisa diakses langsung sebagai file, "
                            + "dan ruang cache tidak cukup untuk fallback salin CHD. "
                            + "Butuh ~" + (need/(1024L*1024L)) + " MiB, tersedia " + (avail/(1024L*1024L)) + " MiB. "
                            + "Coba pilih folder output via SAF (bukan otomatis MediaStore) atau kosongkan storage.");
                }
                logger.log("Mencoba fallback penuh via cache (salin CHD)...");
            }

            // Fallback hanya bila akses langsung CHD tidak tersedia sama sekali.
            checkCacheSpace(context, chdSize);
            work = new File(context.getFilesDir(),
                    "extract-" + System.currentTimeMillis() + "-" + base);
            if (!work.mkdirs() && !work.isDirectory()) {
                throw new IOException("Gagal membuat folder kerja: " + work.getAbsolutePath());
            }

            File chdCache = new File(work, ChdConverter.sanitize(chdName));
            ChdConverter.copyUriToFile(context, chdUri, chdCache, "Copy CHD: ", logger, token);

            boolean dvd = detectDvd(binary, chdCache, logger, token);
            logger.log("Jenis CHD: " + (dvd ? "DVD" : "CD"));

            if (dvd) {
                File iso = new File(work, base + ".iso");
                runExtract(binary, "extractdvd", chdCache, iso, logger, token);
                deleteDirQuietly(chdCache, logger);
                Uri dest = copyToDestination(context, iso, outputTree, mediaRelativePath,
                        base + ".iso", logger, token);
                logger.log("SELESAI EKSTRAK: " + base + ".iso");
                return dest;
            }

            File cue = new File(work, base + ".cue");
            runExtract(binary, "extractcd", chdCache, cue, logger, token);
            deleteDirQuietly(chdCache, logger);
            return copyCdResult(context, cue, work, outputTree, mediaRelativePath,
                    base, chdName, logger, token);
        } finally {
            if (source != null) {
                source.close();
            }
            if (work != null) {
                deleteDirQuietly(work, logger);
            }
        }
    }

    /**
     * Coba ekstrak langsung ke path filesystem nyata (tanpa copy cache).
     * Ini hanya mungkin jika output bisa diakses sebagai file path seekable.
     * Return null bila tidak bisa, supaya pemanggil memakai fallback cache.
     */
    private static File tryResolveDirectOutputFile(Context context, Uri outputTree,
                                                   String mediaRelativePath,
                                                   String fileName,
                                                   ChdConverter.Logger logger) {
        try {
            // Kasus 1: output tree adalah file:// (folder nyata)
            if (outputTree != null && "file".equals(outputTree.getScheme())) {
                File dir = new File(outputTree.getPath());
                if (dir.isDirectory() && dir.canWrite()) return uniqueFile(dir, fileName);
            }
            // Kasus 2: output otomatis MediaStore -> coba path /sdcard/Download/...
            if (outputTree == null && mediaRelativePath != null) {
                String rel = OutputFolder.mediaStoreRelativePath(mediaRelativePath);
                File dir = new File("/storage/emulated/0/" + rel);
                if (!dir.exists()) dir.mkdirs();
                if (dir.isDirectory() && dir.canWrite()) {
                    File f = uniqueFile(dir, fileName);
                    // Pastikan benar-benar bisa dibuat/tulis oleh proses ini.
                    if (f.createNewFile() || f.exists()) {
                        // kosongkan untuk chdman -f
                        try (FileOutputStream fos = new FileOutputStream(f)) { /* truncate */ }
                        logger.log("Output langsung ke path: " + f.getAbsolutePath());
                        return f;
                    }
                }
            }
        } catch (Throwable t) {
            logger.log("Path langsung tidak tersedia: " + t);
        }
        return null;
    }

    private static File uniqueFile(File dir, String fileName) {
        File f = new File(dir, fileName);
        if (!f.exists()) return f;
        String base = fileName;
        String ext = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) { base = fileName.substring(0, dot); ext = fileName.substring(dot); }
        for (int i = 1; i < 100; i++) {
            File c = new File(dir, base + "_" + i + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static Uri scanToMediaStore(Context context, File file, String relativePath,
                                        String mime, ChdConverter.Logger logger) {
        // File sudah ditulis langsung di path nyata. Jangan insert row MediaStore baru
        // (bisa bikin entri duplikat/dangling). Cukup minta scanner index file yang ada.
        try {
            android.media.MediaScannerConnection.scanFile(context,
                    new String[]{file.getAbsolutePath()}, new String[]{mime}, null);
            logger.log("MediaStore scan diminta: " + file.getName());
        } catch (Throwable t) {
            logger.log("MediaStore scan skipped: " + t);
        }
        return Uri.fromFile(file);
    }

    /**
     * Streaming DVD langsung ke dokumen tujuan (MediaStore/SAF/USB) tanpa
     * file temp. Data mengalir CHD -> chdman -> FD tujuan.
     * Return null bila gagal, supaya pemanggil memakai fallback semi-direct.
     */
    private static Uri extractDvdToFd(Context context, File binary, FdPath in,
                                      Uri outputTree, String mediaRelativePath,
                                      String base, long expectedBytes,
                                      ChdConverter.Logger logger,
                                      ChdConverter.CancelToken token)
            throws Exception {
        Uri dest = null;
        FdPath out = null;
        try {
            String spaceError = StorageGuard.checkDestinationSpace(context, expectedBytes, outputTree);
            if (spaceError != null) throw new IOException(spaceError);

            dest = createDest(context, outputTree, mediaRelativePath, base + ".iso", logger);
            out = FdPath.openWrite(context, dest);
            logger.log("Streaming langsung ke tujuan (tanpa file temp): "
                    + OutputFolder.name(context, dest));
            long written = runExtractToFd(binary, "extractdvd", in, out,
                    expectedBytes, logger, token);
            out.close();
            out = null;
            if (written <= 0) {
                written = ChdConverter.fileSize(context, dest);
            }
            if (written <= 0 && expectedBytes > 0) {
                // Sebagian provider tidak melaporkan ukuran lewat fstat/query
                // walau chdman sudah selesai menulis. Exit code 0 + ukuran
                // yang diketahui dari header CHD cukup untuk dianggap sukses.
                written = expectedBytes;
            }
            if (written <= 0) {
                throw new IOException("Hasil ekstrak kosong (0 byte)");
            }
            ChdConverter.clearPending(context, dest);
            logger.log("SELESAI EKSTRAK: " + OutputFolder.name(context, dest)
                    + " (langsung ke tujuan, " + (written / (1024L * 1024L)) + " MiB)");
            Uri result = dest;
            dest = null;
            return result;
        } catch (ChdConverter.CancelledException e) {
            throw e;
        } catch (Throwable t) {
            logger.log("Streaming langsung ke tujuan gagal: " + t);
            return null;
        } finally {
            if (out != null) out.close();
            if (dest != null) ChdConverter.deleteDocumentQuietly(context, dest, logger);
        }
    }

    /** Streaming CD MODE1/2048 langsung ke dokumen tujuan (tanpa temp besar). */
    private static Uri extractCdIsoToFd(Context context, File binary, FdPath in,
                                        Uri outputTree, String mediaRelativePath,
                                        String base, long expectedBytes,
                                        ChdConverter.Logger logger,
                                        ChdConverter.CancelToken token)
            throws Exception {
        Uri dest = null;
        FdPath out = null;
        File cue = null;
        try {
            String spaceError = StorageGuard.checkDestinationSpace(context, expectedBytes, outputTree);
            if (spaceError != null) throw new IOException(spaceError);

            dest = createDest(context, outputTree, mediaRelativePath, base + ".iso", logger);
            out = FdPath.openWrite(context, dest);
            cue = new File(context.getFilesDir(),
                    "cdtoc-" + System.currentTimeMillis() + ".cue");
            logger.log("Streaming CD MODE1/2048 langsung ke tujuan (tanpa file temp): "
                    + OutputFolder.name(context, dest));
            long written = runExtractCdToFd(binary, in, out,
                    cue.getAbsolutePath(), expectedBytes, logger, token);
            out.close();
            out = null;
            if (written <= 0) {
                written = ChdConverter.fileSize(context, dest);
            }
            if (written <= 0 && expectedBytes > 0) {
                written = expectedBytes;
            }
            if (written <= 0) {
                throw new IOException("Hasil ekstrak kosong (0 byte)");
            }
            ChdConverter.clearPending(context, dest);
            logger.log("SELESAI EKSTRAK: " + OutputFolder.name(context, dest)
                    + " (langsung ke tujuan, " + (written / (1024L * 1024L))
                    + " MiB, CD MODE1/2048)");
            Uri result = dest;
            dest = null;
            return result;
        } catch (ChdConverter.CancelledException e) {
            throw e;
        } catch (Throwable t) {
            logger.log("Streaming CD ISO langsung ke tujuan gagal: " + t);
            return null;
        } finally {
            if (out != null) out.close();
            deleteQuietly(cue);
            if (dest != null) ChdConverter.deleteDocumentQuietly(context, dest, logger);
        }
    }

    /**
     * Streaming CD multi-track (BIN+CUE) langsung ke dokumen tujuan.
     * BIN ditulis langsung ke FD tujuan; CUE kecil ditulis ke dokumen kedua.
     */
    private static Uri extractCdBinToFd(Context context, File binary, FdPath in,
                                        Uri outputTree, String mediaRelativePath,
                                        String base, long expectedBytes, String cuePath,
                                        ChdConverter.Logger logger,
                                        ChdConverter.CancelToken token)
            throws Exception {
        Uri binDest = null;
        Uri cueDest = null;
        FdPath out = null;
        try {
            binDest = createDest(context, outputTree, mediaRelativePath, base + ".bin", logger);
            out = FdPath.openWrite(context, binDest);
            logger.log("Streaming BIN langsung ke tujuan (tanpa file temp): "
                    + OutputFolder.name(context, binDest));
            long written = runExtractCdToFd(binary, in, out, cuePath,
                    expectedBytes, logger, token);
            out.close();
            out = null;
            if (written <= 0) {
                written = ChdConverter.fileSize(context, binDest);
            }
            if (written <= 0 && expectedBytes > 0) {
                written = expectedBytes;
            }
            if (written <= 0) {
                throw new IOException("Hasil ekstrak BIN kosong (0 byte)");
            }

            String binName = OutputFolder.name(context, binDest);
            String adjusted = setCueBinName(readText(new File(cuePath)), binName);
            cueDest = createDest(context, outputTree, mediaRelativePath, base + ".cue", logger);
            writeText(context, cueDest, adjusted);
            ChdConverter.clearPending(context, cueDest);
            ChdConverter.clearPending(context, binDest);
            logger.log("SELESAI EKSTRAK: " + binName + " + "
                    + OutputFolder.name(context, cueDest) + " (langsung ke tujuan)");
            Uri result = binDest;
            binDest = null;
            cueDest = null;
            return result;
        } catch (ChdConverter.CancelledException e) {
            throw e;
        } catch (Throwable t) {
            logger.log("Streaming BIN langsung ke tujuan gagal: " + t);
            return null;
        } finally {
            if (out != null) out.close();
            if (binDest != null) ChdConverter.deleteDocumentQuietly(context, binDest, logger);
            if (cueDest != null) ChdConverter.deleteDocumentQuietly(context, cueDest, logger);
        }
    }

    /**
     * Fallback semi-direct: baca CHD langsung via FD (tanpa salin CHD ke cache),
     * tulis output ISO ke file temp nyata di cache (chdman butuh path seekable),
     * lalu salin ISO ke tujuan MediaStore/SAF. Ini menghindari salin CHD (hemat ~1x ukuran CHD).
     */
    private static Uri extractSemiDirect(Context context, File binary, FdPath in,
                                         ChdHeader.Info info, Uri outputTree,
                                         String mediaRelativePath, String base,
                                         long chdSize,
                                         ChdConverter.Logger logger,
                                         ChdConverter.CancelToken token)
            throws Exception {
        if (in == null || info == null) return null;
        if (info.kind != ChdHeader.DVD && info.kind != ChdHeader.CD_ISO) {
            // CD multi-track (BIN+CUE) lebih kompleks; biarkan fallback cache lama.
            return null;
        }
        long expectedBytes = info.expectedBytes;
        long avail = context.getCacheDir().getUsableSpace();
        long need = (expectedBytes > 0 ? expectedBytes : (chdSize > 0 ? chdSize * 2 : 0)) + 256L * 1024L * 1024L;
        if (need > 0 && avail > 0 && avail < need) {
            logger.log("Fallback semi-direct tidak cukup ruang cache untuk output temp. Butuh ~"
                    + (need/(1024L*1024L)) + " MiB, tersedia " + (avail/(1024L*1024L)) + " MiB.");
            return null;
        }

        File tempIso = new File(context.getCacheDir(), "extract-tmp-" + System.currentTimeMillis() + "-" + base + ".iso");
        Uri dest = null;
        try {
            logger.log("Ekstrak ke temp: " + tempIso.getAbsolutePath());
            if (info.kind == ChdHeader.DVD) {
                runExtract(binary, "extractdvd", in, tempIso.getAbsolutePath(), logger, token);
            } else {
                // CD MODE1/2048
                File cue = new File(context.getCacheDir(), "cdtoc-" + System.currentTimeMillis() + ".cue");
                try {
                    runExtractCdToFile(binary, in, tempIso.getAbsolutePath(), cue.getAbsolutePath(), logger, token);
                } finally {
                    deleteQuietly(cue);
                }
            }
            if (!tempIso.exists() || tempIso.length() == 0) {
                throw new IOException("Hasil ekstrak temp kosong");
            }
            logger.log("Ekstrak temp selesai: " + (tempIso.length()/(1024L*1024L)) + " MiB. Menyalin ke tujuan...");
            dest = copyToDestination(context, tempIso, outputTree, mediaRelativePath, base + ".iso", logger, token);
            logger.log("SELESAI EKSTRAK: " + base + ".iso (semi-direct, tanpa salin CHD)");
            return dest;
        } catch (ChdConverter.CancelledException e) {
            deleteQuietly(tempIso);
            throw e;
        } catch (Throwable t) {
            deleteQuietly(tempIso);
            logger.log("Fallback semi-direct gagal: " + t);
            return null;
        } finally {
            deleteQuietly(tempIso);
        }
    }

    private static void runExtractCdToFile(File binary, FdPath in, String outBinPath, String cuePath,
                                           ChdConverter.Logger logger, ChdConverter.CancelToken token)
            throws Exception {
        logger.log("Menjalankan: chdman extractcd (semi-direct)...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add("extractcd");
        command.add("-i");
        command.add(FD_IN);
        command.add("-o");
        command.add(cuePath);
        command.add("-ob");
        command.add(outBinPath);
        command.add("-f");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", binary.getParentFile().getAbsolutePath());
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        runExtractProcess(startWithFds(pb, in, null), "extractcd", logger, token);
    }

    /**
     * Ekstrak DVD langsung ke path filesystem nyata (tanpa copy cache).
     * Return null bila tidak ada path nyata yang bisa ditulis (mis. target hanya MediaStore/SAF URI).
     */
    private static Uri extractDvdDirect(Context context, File binary,
                                        Uri chdUri, Uri outputTree,
                                        String mediaRelativePath, String base,
                                        long expectedBytes,
                                        ChdConverter.Logger logger,
                                        ChdConverter.CancelToken token)
            throws Exception {
        FdPath in = null;
        File outFile = null;
        try {
            in = FdPath.openRead(context, chdUri);
            if (!in.isSeekable()) {
                throw new IOException("File descriptor CHD tidak mendukung seek");
            }

            outFile = tryResolveDirectOutputFile(context, outputTree, mediaRelativePath, base + ".iso", logger);
            if (outFile == null) {
                logger.log("Output tidak punya path filesystem nyata (target MediaStore/SAF).");
                Uri streamed = extractDvdToFd(context, binary, in, outputTree,
                        mediaRelativePath, base, expectedBytes, logger, token);
                if (streamed != null) {
                    return streamed;
                }
                logger.log("Streaming langsung gagal; ekstrak ke cache lalu salin.");
                return null;
            }

            if (expectedBytes > 0) {
                String spaceError = StorageGuard.checkDestinationSpace(context, expectedBytes, outputTree);
                if (spaceError != null) throw new IOException(spaceError);
            }
            logger.log("Mengekstrak DVD langsung ke: " + outFile.getAbsolutePath());
            runExtract(binary, "extractdvd", in, outFile.getAbsolutePath(), logger, token);
            if (!outFile.exists() || outFile.length() == 0) {
                throw new IOException("Hasil ekstrak kosong");
            }
            logger.log("SELESAI EKSTRAK: " + outFile.getName() + " (langsung, "
                    + (outFile.length() / (1024L * 1024L)) + " MiB)");
            if (outputTree == null && mediaRelativePath != null) {
                return scanToMediaStore(context, outFile, mediaRelativePath,
                        OutputFolder.mimeFor(outFile.getName()), logger);
            }
            return Uri.fromFile(outFile);
        } catch (ChdConverter.CancelledException e) {
            deleteQuietly(outFile);
            throw e;
        } catch (Throwable t) {
            deleteQuietly(outFile);
            logger.log("Ekstrak langsung (path) gagal: " + t);
            return null;
        } finally {
            if (in != null) in.close();
        }
    }

    /**
     * Ekstrak CD satu track MODE1/2048 langsung ke path filesystem nyata.
     * Return null bila output bukan path nyata (MediaStore/SAF) -> semi-direct/cache fallback.
     */
    private static Uri extractCdIsoDirect(Context context, File binary,
                                          Uri chdUri, Uri outputTree,
                                          String mediaRelativePath, String base,
                                          long expectedBytes,
                                          ChdConverter.Logger logger,
                                          ChdConverter.CancelToken token)
            throws Exception {
        FdPath in = null;
        File cue = null;
        File outFile = null;
        try {
            in = FdPath.openRead(context, chdUri);
            if (!in.isSeekable()) {
                throw new IOException("File descriptor CHD tidak mendukung seek");
            }
            outFile = tryResolveDirectOutputFile(context, outputTree, mediaRelativePath, base + ".iso", logger);
            if (outFile == null) {
                logger.log("Output tidak punya path filesystem nyata (target MediaStore/SAF).");
                Uri streamed = extractCdIsoToFd(context, binary, in, outputTree,
                        mediaRelativePath, base, expectedBytes, logger, token);
                if (streamed != null) {
                    return streamed;
                }
                logger.log("Streaming langsung gagal; CD ISO akan pakai mode semi-direct/cache.");
                return null;
            }
            if (expectedBytes > 0) {
                String spaceError = StorageGuard.checkDestinationSpace(context, expectedBytes, outputTree);
                if (spaceError != null) throw new IOException(spaceError);
            }
            cue = new File(context.getFilesDir(), "cdtoc-" + System.currentTimeMillis() + ".cue");
            logger.log("Mengekstrak CD (MODE1/2048) langsung ke: " + outFile.getAbsolutePath());
            runExtractCdToFile(binary, in, outFile.getAbsolutePath(), cue.getAbsolutePath(), logger, token);
            if (!outFile.exists() || outFile.length() == 0) {
                throw new IOException("Hasil ekstrak kosong");
            }
            logger.log("SELESAI EKSTRAK: " + outFile.getName() + " (langsung, "
                    + (outFile.length() / (1024L * 1024L)) + " MiB, CD MODE1/2048)");
            if (outputTree == null && mediaRelativePath != null) {
                return scanToMediaStore(context, outFile, mediaRelativePath,
                        OutputFolder.mimeFor(outFile.getName()), logger);
            }
            return Uri.fromFile(outFile);
        } catch (ChdConverter.CancelledException e) {
            deleteQuietly(outFile);
            throw e;
        } catch (Throwable t) {
            deleteQuietly(outFile);
            logger.log("Ekstrak CD ISO langsung gagal: " + t);
            return null;
        } finally {
            if (cue != null && cue.exists() && !cue.delete()) {
                logger.log("WARNING: gagal hapus CUE sementara: " + cue);
            }
            if (in != null) in.close();
        }
    }

    /**
     * Ekstrak CD multi-track (BIN+CUE). Coba langsung ke path nyata; kalau tidak bisa
     * (MediaStore/SAF) pakai temp file lalu salin hasil (tanpa salin CHD).
     */
    private static Uri extractCdDirect(Context context, File binary,
                                       Uri chdUri, Uri outputTree,
                                       String mediaRelativePath, String base,
                                       long expectedBytes,
                                       ChdConverter.Logger logger,
                                       ChdConverter.CancelToken token)
            throws Exception {
        FdPath in = null;
        File cue = new File(context.getFilesDir(), "cdtoc-" + System.currentTimeMillis() + ".cue");
        try {
            in = FdPath.openRead(context, chdUri);
            if (!in.isSeekable()) throw new IOException("File descriptor CHD tidak mendukung seek");

            File outBinFile = tryResolveDirectOutputFile(context, outputTree, mediaRelativePath, base + ".bin", logger);
            if (outBinFile != null) {
                try {
                    logger.log("Mengekstrak CD (BIN+CUE) langsung ke: " + outBinFile.getAbsolutePath());
                    runExtractCdToFile(binary, in, outBinFile.getAbsolutePath(), cue.getAbsolutePath(), logger, token);
                    if (!outBinFile.exists() || outBinFile.length() == 0) {
                        throw new IOException("Hasil ekstrak BIN kosong");
                    }
                    // tulis CUE di folder yang sama
                    String cueText = readText(cue);
                    String adjusted = setCueBinName(cueText, outBinFile.getName());
                    File outCueFile = new File(outBinFile.getParentFile(), baseName(outBinFile.getName()) + ".cue");
                    try (FileOutputStream fos = new FileOutputStream(outCueFile)) {
                        fos.write(adjusted.getBytes("UTF-8"));
                        fos.flush();
                    }
                    logger.log("SELESAI EKSTRAK: " + outBinFile.getName() + " + " + outCueFile.getName() + " (langsung)");
                    if (outputTree == null && mediaRelativePath != null) {
                        scanToMediaStore(context, outCueFile, mediaRelativePath,
                                OutputFolder.mimeFor(outCueFile.getName()), logger);
                        return scanToMediaStore(context, outBinFile, mediaRelativePath,
                                OutputFolder.mimeFor(outBinFile.getName()), logger);
                    }
                    return Uri.fromFile(outBinFile);
                } catch (ChdConverter.CancelledException e) {
                    deleteQuietly(outBinFile); throw e;
                } catch (Throwable t) {
                    deleteQuietly(outBinFile);
                    logger.log("Ekstrak CD langsung (path) gagal: " + t);
                    return null;
                }
            }

            // Streaming langsung ke tujuan (tanpa temp BIN besar)
            logger.log("Output tidak punya path nyata; coba streaming BIN+CUE langsung ke tujuan.");
            Uri streamed = extractCdBinToFd(context, binary, in, outputTree,
                    mediaRelativePath, base, expectedBytes, cue.getAbsolutePath(), logger, token);
            if (streamed != null) {
                return streamed;
            }

            // Fallback semi-direct: temp BIN+CUE lalu salin (tanpa salin CHD)
            logger.log("Streaming langsung gagal; CD BIN+CUE pakai temp lalu salin (tanpa salin CHD).");
            File tempBin = new File(context.getCacheDir(), "extract-tmp-" + System.currentTimeMillis() + "-" + base + ".bin");
            try {
                runExtractCdToFile(binary, in, tempBin.getAbsolutePath(), cue.getAbsolutePath(), logger, token);
                if (!tempBin.exists() || tempBin.length() == 0) throw new IOException("Hasil ekstrak BIN kosong");
                return copyCdPair(context, tempBin, readText(cue), outputTree, mediaRelativePath, base, logger, token);
            } finally {
                deleteQuietly(tempBin);
            }
        } finally {
            if (cue != null && cue.exists() && !cue.delete()) logger.log("WARNING: gagal hapus CUE sementara: " + cue);
            if (in != null) in.close();
        }
    }

    private static Uri copyCdResult(Context context, File cue, File work,
                                     Uri outputTree, String mediaRelativePath,
                                     String base, String chdName,
                                     ChdConverter.Logger logger,
                                     ChdConverter.CancelToken token)
            throws Exception {
        File bin = findBin(cue, work);
        if (bin == null) {
            throw new IOException("chdman tidak menghasilkan file BIN untuk " + chdName);
        }

        String cueText = readText(cue);
        if (isPlainIso(cueText)) {
            // Satu track data 2048 byte: BIN sama persis dengan ISO asli.
            Uri dest = copyToDestination(context, bin, outputTree, mediaRelativePath,
                    base + ".iso", logger, token);
            logger.log("SELESAI EKSTRAK: " + base + ".iso "
                    + "(CD satu track MODE1/2048)");
            return dest;
        }
        return copyCdPair(context, bin, cueText, outputTree, mediaRelativePath,
                base, logger, token);
    }

    private static Uri copyCdPair(Context context, File bin, String cueText,
                                  Uri outputTree, String mediaRelativePath,
                                  String base, ChdConverter.Logger logger,
                                  ChdConverter.CancelToken token) throws Exception {
        String spaceError = StorageGuard.checkDestinationSpace(
                context, bin == null ? -1 : bin.length(), outputTree);
        if (spaceError != null) {
            throw new IOException(spaceError);
        }
        Uri binDest = createDest(context, outputTree, mediaRelativePath,
                base + ".bin", logger);
        try {
            ChdExporter.copy(context, bin, binDest, chdLogger(logger), token);
            ChdConverter.clearPending(context, binDest);
            String binName = OutputFolder.name(context, binDest);

            String adjusted = setCueBinName(cueText, binName);
            Uri cueDest = createDest(context, outputTree, mediaRelativePath,
                    base + ".cue", logger);
            try {
                writeText(context, cueDest, adjusted);
                ChdConverter.clearPending(context, cueDest);
            } catch (Throwable t) {
                // Jangan tinggalkan pasangan BIN tanpa CUE (tidak bisa dipakai).
                ChdConverter.deleteDocumentQuietly(context, cueDest, logger);
                ChdConverter.deleteDocumentQuietly(context, binDest, logger);
                throw t;
            }
            logger.log("SELESAI EKSTRAK: " + binName + " + " + base + ".cue "
                    + "(CD multi-track/audio)");
        } catch (Throwable t) {
            ChdConverter.deleteDocumentQuietly(context, binDest, logger);
            throw t;
        }
        return binDest;
    }

    private static Uri copyToDestination(Context context, File source,
                                          Uri outputTree, String mediaRelativePath,
                                          String fileName, ChdConverter.Logger logger,
                                          ChdConverter.CancelToken token)
            throws Exception {
        String spaceError = StorageGuard.checkDestinationSpace(
                context, source == null ? -1 : source.length(), outputTree);
        if (spaceError != null) {
            throw new IOException(spaceError);
        }
        Uri dest = createDest(context, outputTree, mediaRelativePath, fileName, logger);
        try {
            ChdExporter.copy(context, source, dest, chdLogger(logger), token);
        } catch (Throwable t) {
            ChdConverter.deleteDocumentQuietly(context, dest, logger);
            throw t;
        }
        ChdConverter.clearPending(context, dest);
        return dest;
    }

    private static ChdExporter.Logger chdLogger(final ChdConverter.Logger logger) {
        return new ChdExporter.Logger() {
            @Override
            public void log(String message) {
                logger.log(message);
            }
        };
    }

    private static Uri createDest(Context context, Uri outputTree,
                                  String mediaRelativePath, String fileName,
                                  ChdConverter.Logger logger) throws Exception {
        String extension = extension(fileName);
        if (outputTree != null) {
            return ChdConverter.createOutput(context, outputTree, fileName, extension, logger);
        }
        return ChdConverter.createMediaOutput(context, mediaRelativePath, fileName, extension, logger);
    }

    /**
     * Pindahkan sementara fd 0/2 aplikasi ke FD sumber/tujuan, lalu
     * kembalikan seperti semula setelah proses anak dibuat. Proses anak
     * mewarisi salinan FD-nya sendiri, jadi aman dipulihkan langsung.
     */
    private static final class SavedFds {
        FileDescriptor in;
        FileDescriptor err;
    }

    private static SavedFds installFds(FdPath in, FdPath out) throws IOException {
        synchronized (FD_LOCK) {
            SavedFds saved = new SavedFds();
            try {
                saved.in = Os.dup(FileDescriptor.in);
                if (out != null) {
                    saved.err = Os.dup(FileDescriptor.err);
                }
                if (in != null) {
                    Os.lseek(in.pfd.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                    Os.dup2(in.pfd.getFileDescriptor(), 0);
                }
                if (out != null) {
                    Os.lseek(out.pfd.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                    Os.dup2(out.pfd.getFileDescriptor(), 2);
                }
                return saved;
            } catch (Throwable t) {
                restoreFds(saved);
                throw new IOException("Gagal menyiapkan file descriptor: " + t, t);
            }
        }
    }

    private static void restoreFds(SavedFds saved) {
        if (saved == null) {
            return;
        }
        synchronized (FD_LOCK) {
            try {
                if (saved.in != null) {
                    Os.dup2(saved.in, 0);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (saved.err != null) {
                    Os.dup2(saved.err, 2);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (saved.in != null) {
                    Os.close(saved.in);
                }
            } catch (Throwable ignored) {
            }
            try {
                if (saved.err != null) {
                    Os.close(saved.err);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static Process startWithFds(ProcessBuilder pb, FdPath in, FdPath out)
            throws IOException {
        SavedFds saved = installFds(in, out);
        try {
            return pb.start();
        } finally {
            restoreFds(saved);
        }
    }

    /** Baca header CHD: metadata CHT2 = CD, tag DVD / unit 2048 = DVD. */
    private static boolean detectDvd(File binary, File chd, ChdConverter.Logger logger,
                                     ChdConverter.CancelToken token)
            throws Exception {
        return detectDvd(binary, chd.getAbsolutePath(), null, logger, token);
    }

    /**
     * Deteksi CHD yang masih berupa file descriptor. FD sumber dipasang di
     * stdin anak (fd 0); libfdshim.so mengubah path /fdsafe/0 menjadi
     * dup(0), sehingga file SAF/USB tidak perlu dibuka ulang lewat path.
     */
    private static boolean detectDvd(File binary, FdPath chd,
                                     ChdConverter.Logger logger,
                                     ChdConverter.CancelToken token)
            throws Exception {
        return detectDvd(binary, null, chd, logger, token);
    }

    private static boolean detectDvd(File binary, String chdPath, FdPath stdin,
                                     ChdConverter.Logger logger,
                                     ChdConverter.CancelToken token)
            throws Exception {
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add("info");
        command.add("-i");
        command.add(stdin != null ? FD_IN : chdPath);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH",
                binary.getParentFile().getAbsolutePath());
        if (stdin != null) {
            pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        }

        Process process = stdin != null ? startWithFds(pb, stdin, null) : pb.start();
        if (token != null) {
            token.setProcess(process);
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        Boolean dvd = null;
        String line;
        List<String> tail = new ArrayList<String>();
        try {
            while ((line = reader.readLine()) != null) {
                if (token != null && token.isCancelled()) {
                    process.destroy();
                    throw new ChdConverter.CancelledException(
                            "Pemeriksaan CHD dibatalkan oleh user.");
                }
                String cleaned = line.replace('\r', ' ').trim();
                if (cleaned.length() > 0) {
                    tail.add(cleaned);
                    if (tail.size() > 6) {
                        tail.remove(0);
                    }
                }
                String upper = cleaned.toUpperCase(Locale.US);
                if (upper.contains("TAG='CHT2'")) {
                    dvd = Boolean.FALSE;
                } else if (upper.contains("TAG='DVD")) {
                    dvd = Boolean.TRUE;
                } else if (upper.startsWith("UNIT SIZE:")) {
                    int idx = upper.indexOf("UNIT SIZE:");
                    String numPart = idx >= 0 ? cleaned.substring(idx + "UNIT SIZE:".length()) : cleaned;
                    long unit = parseNumber(numPart);
                    if (unit == 2448) {
                        dvd = Boolean.FALSE;
                    } else if (unit == 2048) {
                        dvd = Boolean.TRUE;
                    }
                }
            }
        } catch (ChdConverter.CancelledException e) {
            process.destroy();
            throw e;
        } catch (IOException e) {
            if (token != null && token.isCancelled()) {
                process.destroy();
                throw new ChdConverter.CancelledException(
                        "Pemeriksaan CHD dibatalkan oleh user.");
            }
            throw e;
        } finally {
            try { reader.close(); } catch (Throwable ignored) {}
        }

        int code = process.waitFor();
        if (token != null) {
            token.setProcess(null);
            if (token.isCancelled()) {
                throw new ChdConverter.CancelledException(
                        "Pemeriksaan CHD dibatalkan oleh user.");
            }
        }
        if (code != 0) {
            StringBuilder detail = new StringBuilder();
            for (String s : tail) {
                if (detail.length() > 0) detail.append(" | ");
                detail.append(s);
            }
            throw new IOException("chdman info gagal dengan kode " + code
                    + (detail.length() == 0 ? "" : ": " + detail));
        }
        if (dvd == null) {
            throw new IOException("Tidak bisa menentukan jenis CHD (CD/DVD). "
                    + "Coba jalankan chdman info manual.");
        }
        return dvd.booleanValue();
    }

    private static void runExtract(File binary, String mode, File chd, File output,
                                   ChdConverter.Logger logger, ChdConverter.CancelToken token)
            throws Exception {
        runExtract(binary, mode, chd.getAbsolutePath(), output.getAbsolutePath(),
                logger, token);
        if (!output.exists() || output.length() == 0) {
            throw new IOException("Hasil ekstrak kosong: " + output.getName());
        }
        logger.log("Ekstrak selesai: " + output.getName() + " ("
                + (output.length() / (1024L * 1024L)) + " MiB)");
    }

    private static void runExtract(File binary, String mode, FdPath in, String outputPath,
                                   ChdConverter.Logger logger, ChdConverter.CancelToken token)
            throws Exception {
        logger.log("Menjalankan: chdman " + mode + " (input langsung)...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add(mode);
        command.add("-i");
        command.add(FD_IN);
        command.add("-o");
        command.add(outputPath);
        command.add("-f");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH",
                binary.getParentFile().getAbsolutePath());
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        runExtractProcess(startWithFds(pb, in, null), mode, logger, token);
    }

    private static void runExtract(File binary, String mode, String chdPath,
                                   String outputPath, ChdConverter.Logger logger,
                                   ChdConverter.CancelToken token)
            throws Exception {
        logger.log("Menjalankan: chdman " + mode + " ...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add(mode);
        command.add("-i");
        command.add(chdPath);
        command.add("-o");
        command.add(outputPath);
        command.add("-f");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH",
                binary.getParentFile().getAbsolutePath());

        Process process = pb.start();
        if (token != null) {
            token.setProcess(process);
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        String line;
        ProcessLogThrottle throttle = new ProcessLogThrottle();
        try {
            while ((line = reader.readLine()) != null) {
                if (token != null && token.isCancelled()) {
                    process.destroy();
                    throw new ChdConverter.CancelledException(
                            "Ekstrak CHD dibatalkan oleh user.");
                }
                String cleaned = line.replace('\r', ' ').trim();
                if (cleaned.length() > 0 && throttle.shouldLog(cleaned,
                        System.currentTimeMillis())) {
                    logger.log("extract> " + cleaned);
                }
            }
        } catch (ChdConverter.CancelledException e) {
            process.destroy();
            throw e;
        } catch (IOException e) {
            if (token != null && token.isCancelled()) {
                process.destroy();
                throw new ChdConverter.CancelledException(
                        "Ekstrak CHD dibatalkan oleh user.");
            }
            throw e;
        } finally {
            try { reader.close(); } catch (Throwable ignored) {}
        }

        int code = process.waitFor();
        if (token != null) {
            token.setProcess(null);
            if (token.isCancelled()) {
                throw new ChdConverter.CancelledException(
                        "Ekstrak CHD dibatalkan oleh user.");
            }
        }
        if (code != 0) {
            throw new IOException("chdman " + mode + " gagal dengan kode " + code);
        }
    }


    /**
     * Ekstrak DVD langsung ke dokumen tujuan (MediaStore/SAF/USB) lewat FD.
     * FD sumber dipasang di stdin (fd 0) dan FD tujuan di stderr (fd 2).
     * libfdshim.so mengubah /fdsafe/N menjadi dup(N), sehingga chdman menulis
     * langsung ke file tujuan tanpa file temp dan tanpa salinan hasil.
     *
     * Catatan: redirectErrorStream(true) TIDAK boleh dipakai karena akan
     * mengganti fd 2 dan merusak tujuan output. Dengan PS2CHD_FD_OUTPUT,
     * libfdshim.so menyimpan fd 2 sebagai fd data lalu mengarahkan fd 2 ke
     * /dev/null, sehingga progres/error chdman tidak masuk ke file hasil.
     * Log chdman tetap ditangkap dari stdout.
     */
    private static long runExtractToFd(File binary, String mode,
                                       FdPath in, FdPath out,
                                       long expectedBytes,
                                       ChdConverter.Logger logger,
                                       ChdConverter.CancelToken token)
            throws Exception {
        logger.log("Menjalankan: chdman " + mode + " (output langsung ke tujuan)...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add(mode);
        command.add("-i");
        command.add(FD_IN);
        command.add("-o");
        command.add(FD_OUT);
        command.add("-f");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().put("LD_LIBRARY_PATH",
                binary.getParentFile().getAbsolutePath());
        pb.environment().put(FD_OUTPUT_ENV, "1");
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process process = startWithFds(pb, in, out);
        runExtractProcess(process, mode, logger, token, out, expectedBytes);
        return finishFdOutput(out, logger);
    }

    /**
     * Ekstrak CD langsung ke dokumen tujuan: CUE kecil ditulis ke path biasa,
     * data BIN langsung ke FD tujuan lewat /fdsafe/2.bin.
     */
    private static long runExtractCdToFd(File binary, FdPath in, FdPath out,
                                         String cuePath, long expectedBytes,
                                         ChdConverter.Logger logger,
                                         ChdConverter.CancelToken token)
            throws Exception {
        logger.log("Menjalankan: chdman extractcd (output langsung ke tujuan)...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add("extractcd");
        command.add("-i");
        command.add(FD_IN);
        command.add("-o");
        command.add(cuePath);
        command.add("-ob");
        command.add(FD_OUT);
        command.add("-f");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().put("LD_LIBRARY_PATH",
                binary.getParentFile().getAbsolutePath());
        pb.environment().put(FD_OUTPUT_ENV, "1");
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        pb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process process = startWithFds(pb, in, out);
        runExtractProcess(process, "extractcd", logger, token, out, expectedBytes);
        return finishFdOutput(out, logger);
    }

    /** Ambil ukuran hasil dari FD tujuan, lalu paksa data turun ke storage. */
    private static long finishFdOutput(FdPath out, ChdConverter.Logger logger) {
        long written = out.size();
        if (written <= 0) {
            written = out.sizeBySeek();
        }
        // sync() bisa memakan belasan detik pada USB yang lambat; beri tahu
        // user supaya tidak terkesan proses berhenti setelah 98%.
        logger.log("Menyelesaikan penulisan ke storage...");
        out.sync();
        logger.log("Ukuran hasil: " + (written / (1024L * 1024L)) + " MiB");
        return written;
    }

    /** Hapus file sementara tanpa melempar error. */
    private static void deleteQuietly(File f) {
        if (f == null) {
            return;
        }
        try {
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Pantau ukuran file tujuan selama chdman menulis lewat fd 2. Berguna
     * karena chdman menulis progres ke baris yang sama (\\r) sehingga log
     * teksnya jarang terlihat di UI.
     */
    private static Thread startProgress(final FdPath out, final long expectedBytes,
                                        final ChdConverter.Logger logger) {
        if (out == null) {
            return null;
        }
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                long lastLogged = System.currentTimeMillis();
                long lastSize = -1;
                while (!Thread.currentThread().isInterrupted()) {
                    long size = out.size();
                    if (size <= 0) size = out.sizeBySeek();
                    long now = System.currentTimeMillis();
                    if (size > 0 && size != lastSize && now - lastLogged >= 4000) {
                        if (expectedBytes > 0) {
                            long pct = Math.min(99L, size * 100L / expectedBytes);
                            logger.log("Progres ekstrak: " + (size / (1024L * 1024L))
                                    + " / " + (expectedBytes / (1024L * 1024L))
                                    + " MiB (" + pct + "%)");
                        } else {
                            logger.log("Progres ekstrak: " + (size / (1024L * 1024L))
                                    + " MiB");
                        }
                        lastLogged = now;
                        lastSize = size;
                    } else if (now - lastLogged >= 15000) {
                        // Heartbeat: pada beberapa fd SAF/MediaStore fstat bisa
                        // melaporkan ukuran 0 walau data sudah ditulis.
                        if (size > 0 && expectedBytes > 0) {
                            long pct = Math.min(99L, size * 100L / expectedBytes);
                            logger.log("Masih mengekstrak... " + (size / (1024L * 1024L))
                                    + " / " + (expectedBytes / (1024L * 1024L))
                                    + " MiB (" + pct + "%)");
                        } else if (size > 0) {
                            logger.log("Masih mengekstrak... " + (size / (1024L * 1024L))
                                    + " MiB ditulis");
                        } else {
                            logger.log("Masih mengekstrak... (menunggu progres ukuran file)");
                        }
                        lastLogged = now;
                    }
                    try {
                        Thread.sleep(1000L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "extract-progress");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void stopProgress(Thread thread) {
        if (thread != null) {
            thread.interrupt();
        }
    }

    private static void runExtractProcess(Process process, String mode,
                                          ChdConverter.Logger logger,
                                          ChdConverter.CancelToken token)
            throws Exception {
        runExtractProcess(process, mode, logger, token, null, -1L);
    }

    private static void runExtractProcess(Process process, String mode,
                                          ChdConverter.Logger logger,
                                          ChdConverter.CancelToken token,
                                          FdPath progressOut, long expectedBytes)
            throws Exception {
        if (token != null) {
            token.setProcess(process);
        }
        Thread progress = startProgress(progressOut, expectedBytes, logger);
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        String line;
        ProcessLogThrottle throttle = new ProcessLogThrottle();
        try {
            while ((line = reader.readLine()) != null) {
                if (token != null && token.isCancelled()) {
                    process.destroy();
                    throw new ChdConverter.CancelledException(
                            "Ekstrak CHD dibatalkan oleh user.");
                }
                String cleaned = line.replace('\r', ' ').trim();
                if (cleaned.length() > 0 && throttle.shouldLog(cleaned,
                        System.currentTimeMillis())) {
                    logger.log("extract> " + cleaned);
                }
            }
        } catch (ChdConverter.CancelledException e) {
            process.destroy();
            throw e;
        } catch (IOException e) {
            if (token != null && token.isCancelled()) {
                process.destroy();
                throw new ChdConverter.CancelledException(
                        "Ekstrak CHD dibatalkan oleh user.");
            }
            throw e;
        } finally {
            stopProgress(progress);
            try { reader.close(); } catch (Throwable ignored) {}
            try { process.getInputStream().close(); } catch (Throwable ignored) {}
        }

        int code = process.waitFor();
        if (token != null) {
            token.setProcess(null);
            if (token.isCancelled()) {
                throw new ChdConverter.CancelledException(
                        "Ekstrak CHD dibatalkan oleh user.");
            }
        }
        if (code != 0) {
            throw new IOException("chdman " + mode + " gagal dengan kode " + code);
        }
    }

    private static File findBin(File cue, File work) throws IOException {
        String text = readText(cue);
        java.util.regex.Pattern quoted = java.util.regex.Pattern.compile(
                "(?im)^\\s*FILE\\s+\"([^\"]+)\"");
        java.util.regex.Matcher m = quoted.matcher(text);
        if (!m.find()) {
            java.util.regex.Pattern plain = java.util.regex.Pattern.compile(
                    "(?im)^\\s*FILE\\s+(\\S+)");
            m = plain.matcher(text);
            if (!m.find()) {
                return null;
            }
        }
        String name = m.group(1);
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        File bin = new File(work, name);
        if (bin.exists() && bin.length() > 0) {
            return bin;
        }
        // chdman biasanya memakai nama dasar yang sama dengan CUE.
        File fallback = new File(work, baseName(cue.getName()) + ".bin");
        return fallback.exists() && fallback.length() > 0 ? fallback : null;
    }

    /** True jika CUE hanya berisi satu track data MODE1/2048. */
    private static boolean isPlainIso(String cueText) {
        int tracks = 0;
        boolean mode1_2048 = false;
        boolean audioOrOther = false;
        String[] lines = cueText.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim().toUpperCase(Locale.US);
            if (line.startsWith("TRACK")) {
                tracks++;
                if (line.contains("MODE1/2048")) {
                    mode1_2048 = true;
                }
                if (line.contains("AUDIO") || line.contains("MODE2")
                        || line.contains("MODE1/2352")) {
                    audioOrOther = true;
                }
            }
        }
        return tracks == 1 && mode1_2048 && !audioOrOther;
    }

    /** Ganti nama file BIN di baris FILE agar cocok dengan nama output aktual. */
    private static String setCueBinName(String cueText, String binName) {
        String safe = binName.replace("\\", "\\\\").replace("$", "\\$");
        return cueText.replaceFirst("(?im)^(\\s*FILE\\s+)(\"[^\"]*\"|\\S+)",
                "$1\"" + safe + "\"");
    }

    private static String readText(File file) throws IOException {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
                if (sb.length() > 1024 * 1024) {
                    throw new IOException("CUE terlalu besar: " + file.getName());
                }
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    private static void writeText(Context context, Uri uri, String text)
            throws IOException {
        OutputStream out = context.getContentResolver().openOutputStream(uri, "w");
        if (out == null) {
            throw new IOException("Gagal membuka output: " + uri);
        }
        try {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        } finally {
            out.close();
        }
    }

    private static void checkCacheSpace(Context context, long chdSize)
            throws IOException {
        if (chdSize <= 0) {
            return;
        }
        // Cache menyimpan CHD + hasil ekstrak (DVD bisa ~2x ukuran CHD).
        long need = chdSize * 3L + 128L * 1024L * 1024L;
        long avail = context.getCacheDir().getUsableSpace();
        if (avail > 0 && avail < need) {
            throw new IOException("Ruang cache tidak cukup untuk ekstrak. Butuh ~"
                    + (need / (1024L * 1024L)) + " MiB, tersedia "
                    + (avail / (1024L * 1024L)) + " MiB.");
        }
    }

    private static String baseName(String name) {
        String base = ChdConverter.sanitize(name);
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        return base.length() == 0 ? "game" : base;
    }

    private static String extension(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot).toLowerCase(Locale.US) : "";
    }

    private static long parseNumber(String text) {
        if (text == null) {
            return -1;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c == ',' && digits.length() > 0) {
                continue;
            } else if (digits.length() > 0) {
                break;
            }
        }
        if (digits.length() == 0) {
            return -1;
        }
        try {
            return Long.parseLong(digits.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * File descriptor yang bisa diwariskan ke proses chdman lewat
     * /proc/self/fd/N. Dipakai supaya tidak perlu salin file besar ke cache.
     */
    private static final class FdPath {
        private static Method fcntlInt;
        private static boolean fcntlLookedUp;

        final ParcelFileDescriptor pfd;

        private FdPath(ParcelFileDescriptor original) throws IOException {
            // dup() menghasilkan deskriptor baru tanpa FD_CLOEXEC, sehingga
            // chdman (proses anak) bisa membukanya lewat /proc/self/fd/N.
            ParcelFileDescriptor duplicate = ParcelFileDescriptor.dup(
                    original.getFileDescriptor());
            original.close();
            this.pfd = duplicate;
            allowInherit();
        }

        static FdPath openRead(Context context, Uri uri) throws Exception {
            return open(context, uri, "r");
        }

        /**
         * Buka dokumen tujuan untuk ditulis langsung oleh chdman.
         *
         * chdman memakai pwrite(), jadi FD harus seekable (file nyata).
         * Provider yang hanya memberi pipe/FIFO akan ditolak di sini dan
         * pemanggil otomatis memakai fallback semi-direct/cache.
         */
        static FdPath openWrite(Context context, Uri uri) throws Exception {
            Throwable lastError = null;
            // "rw" lebih kompatibel untuk provider yang butuh akses baca-tulis;
            // "w" dipakai bila provider menolak "rw".
            String[] modes = new String[]{"rw", "w"};
            for (String mode : modes) {
                try {
                    FdPath fd = open(context, uri, mode);
                    if (!fd.isSeekable()) {
                        fd.close();
                        throw new IOException("File descriptor tujuan tidak seekable");
                    }
                    try {
                        Os.ftruncate(fd.pfd.getFileDescriptor(), 0);
                    } catch (Throwable ignored) {
                        // Dokumen baru biasanya sudah kosong; abaikan bila
                        // provider tidak mengizinkan ftruncate.
                    }
                    return fd;
                } catch (Throwable t) {
                    lastError = t;
                }
            }
            throw new IOException("Tidak bisa membuka output untuk ditulis langsung: "
                    + lastError, lastError);
        }

        private static FdPath open(Context context, Uri uri, String mode)
                throws Exception {
            ParcelFileDescriptor pfd;
            if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null) {
                int flags;
                if ("w".equals(mode)) {
                    flags = ParcelFileDescriptor.MODE_WRITE_ONLY;
                } else if ("rw".equals(mode)) {
                    flags = ParcelFileDescriptor.MODE_READ_WRITE;
                } else {
                    flags = ParcelFileDescriptor.MODE_READ_ONLY;
                }
                if (!"r".equals(mode)) {
                    flags |= ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE;
                }
                pfd = ParcelFileDescriptor.open(new File(uri.getPath()), flags);
            } else {
                pfd = context.getContentResolver().openFileDescriptor(uri, mode);
            }
            if (pfd == null) {
                throw new IOException("Provider tidak mengembalikan file descriptor: " + uri);
            }
            try {
                return new FdPath(pfd);
            } catch (Throwable t) {
                try { pfd.close(); } catch (Throwable ignored) {}
                throw t;
            }
        }

        /**
         * Kalau tersedia, pastikan FD_CLOEXEC mati. Ini dilakukan lewat
         * refleksi karena beberapa android.jar lama tidak memuat fcntlInt().
         */
        private void allowInherit() {
            try {
                if (!fcntlLookedUp) {
                    fcntlLookedUp = true;
                    fcntlInt = Class.forName("android.system.Os").getMethod(
                            "fcntlInt", FileDescriptor.class, int.class, int.class);
                }
                if (fcntlInt == null) {
                    return;
                }
                FileDescriptor fd = pfd.getFileDescriptor();
                Integer flags = (Integer) fcntlInt.invoke(null, fd,
                        Integer.valueOf(OsConstants.F_GETFD), Integer.valueOf(0));
                if (flags != null && (flags.intValue() & OsConstants.FD_CLOEXEC) != 0) {
                    fcntlInt.invoke(null, fd,
                            Integer.valueOf(OsConstants.F_SETFD),
                            Integer.valueOf(flags.intValue()
                                    & ~OsConstants.FD_CLOEXEC));
                }
            } catch (Throwable ignored) {
                // Kalau gagal, jalur langsung akan gagal dan fallback ke cache.
            }
        }

        boolean isSeekable() {
            try {
                Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        long size() {
            try {
                // getStatSize() adalah hasil stat saat FD dibuka, jadi untuk
                // file yang baru ditulis nilainya masih 0. fstat() membaca
                // ukuran terkini setelah chdman selesai menulis.
                return Os.fstat(pfd.getFileDescriptor()).st_size;
            } catch (Throwable t) {
                try {
                    return pfd.getStatSize();
                } catch (Throwable ignored) {
                    return -1;
                }
            }
        }

        long sizeBySeek() {
            try {
                long cur = Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
                long end = Os.lseek(pfd.getFileDescriptor(), 0, OsConstants.SEEK_END);
                try { Os.lseek(pfd.getFileDescriptor(), cur, OsConstants.SEEK_SET); } catch (Throwable ignored) {}
                return end;
            } catch (Throwable t) {
                return -1;
            }
        }

        void sync() {
            try {
                pfd.getFileDescriptor().sync();
            } catch (Throwable ignored) {
            }
        }

        void close() {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void deleteDirQuietly(File dir, ChdConverter.Logger logger) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteDirQuietly(child, logger);
            }
        }
        if (!dir.delete()) {
            logger.log("WARNING: gagal hapus cache: " + dir.getAbsolutePath());
        }
    }
}
