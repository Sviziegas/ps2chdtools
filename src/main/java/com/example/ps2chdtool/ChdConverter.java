package com.example.ps2chdtool;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Konversi ISO -> CHD, lalu simpan langsung ke folder output pilihan user. */
public final class ChdConverter {

    /** Preset kompresi: cepat, seimbang, atau kecil. */
    public static final int COMPRESS_FAST = 0;
    public static final int COMPRESS_BALANCED = 1;
    public static final int COMPRESS_SMALL = 2;

    /** Sisa ruang cache minimum saat kompresi; konversi dihentikan sebelum penuh. */
    private static final long CACHE_RESERVE_BYTES = 96L * 1024L * 1024L;

    public interface Logger {
        void log(String message);
    }

    public interface CancelToken {
        boolean isCancelled();
        void setProcess(Process process);
    }

    public static class CancelledException extends IOException {
        private static final long serialVersionUID = 1L;

        public CancelledException(String message) {
            super(message);
        }
    }

    /** Penanda bahwa jalur baca langsung gagal; pemanggil boleh salin ke cache. */
    private static class DirectInputException extends IOException {
        private static final long serialVersionUID = 1L;

        DirectInputException(String message) {
            super(message);
        }
    }

    private ChdConverter() {
    }

    public static Uri convert(final Context context, final Uri isoUri,
                              final Uri outputTree, final String mediaRelativePath,
                              final int mediaType, final boolean verify,
                              final int compressionPreset,
                              final Logger logger,
                              final CancelToken cancelToken)
            throws Exception {
        final CancelToken token = token(cancelToken);
        if (outputTree == null && mediaRelativePath == null) {
            throw new IOException("Folder output belum dipilih");
        }

        File binary = prepare(context, logger);
        String displayName = displayName(context, isoUri);
        Uri resolvedIsoUri = resolveReadableUri(context, isoUri, displayName, logger);
        if (resolvedIsoUri == null) resolvedIsoUri = isoUri;
        displayName = stripDuplicateSuffix(displayName);
        Uri sourceUri = resolvedIsoUri;
        if (displayName != null
                && displayName.toLowerCase(java.util.Locale.US).endsWith(".bin")) {
            throw new IOException("File .bin butuh .cue. Pilih file .cue (dan .bin "
                    + "di folder yang sama), atau gunakan .iso/.img.");
        }
        long isoSize = fileSize(context, sourceUri);
        String chdMode = chooseChdMode(mediaType, isoSize);
        checkCancelled(token);

        // Prioritas 1: path nyata yang bisa dibaca (paling stabil, tanpa copy, tanpa FD).
        if (!isCueLike(displayName) && isoSize != 0) {
            File localIso = resolveLocalReadableFile(context, sourceUri, displayName, logger);
            if (localIso != null) {
                logger.log("Akses langsung ke ISO via path nyata (tanpa salin ke cache): " + localIso.getAbsolutePath());
                try {
                    return runChd(context, binary, localIso, localIso.getAbsolutePath(), null,
                            localIso.getName(), displayName, isoSize, chdMode, outputTree,
                            mediaRelativePath, verify, compressionPreset, null,
                            logger, token);
                } catch (Throwable t) {
                    // Jangan langsung fallback copy; coba FD direct dulu.
                    logger.log("Gagal pakai path nyata, coba akses FD langsung: " + t);
                }
            }
        }

        // Prioritas 2: FD langsung (tanpa salin), untuk URI content yang tidak punya path nyata.
        FdHelper direct = null;
        if (!isCueLike(displayName) && !isImgName(displayName) && isoSize != 0) {
            try {
                FdHelper candidate = FdHelper.openRead(context, sourceUri);
                if (candidate.isSeekable() && (isoSize < 0 || candidate.size() == isoSize)) {
                    direct = candidate;
                    logger.log("Akses langsung ke ISO (tanpa salin ke cache).");
                } else {
                    candidate.close();
                }
            } catch (Throwable t) {
                logger.log("Akses langsung tidak tersedia, ISO akan disalin ke cache: " + t);
            }
        }

        if (direct != null) {
            try {
                long cacheAvail = context.getCacheDir().getUsableSpace();
                long cacheNeed = isoSize + 256L * 1024L * 1024L;
                if (isoSize > 0 && cacheAvail > 0 && cacheAvail < cacheNeed) {
                    throw new IOException("Ruang cache untuk CHD hasil tidak cukup. Butuh ~"
                            + (cacheNeed / (1024L * 1024L)) + " MiB, tersedia "
                            + (cacheAvail / (1024L * 1024L)) + " MiB.");
                }
                try {
                    return runChd(context, binary, null, "/proc/self/fd/0", direct.path,
                            displayName, displayName, isoSize, chdMode, outputTree,
                            mediaRelativePath, verify, compressionPreset, null,
                            logger, token);
                } catch (DirectInputException e) {
                    logger.log(e.getMessage() + " ISO akan disalin ke cache.");
                }
            } finally {
                direct.close();
            }
        }

        checkCacheSpace(context, isoSize);
        checkCancelled(token);
        final File isoCache = copyToCache(context, sourceUri, displayName, logger, token);

        try {
            return runChd(context, binary, isoCache, isoCache.getAbsolutePath(), null,
                    isoCache.getName(), displayName, isoSize, chdMode,
                    outputTree, mediaRelativePath, verify, compressionPreset,
                    new Runnable() {
                        @Override
                        public void run() {
                            // Salinan ISO tidak dipakai lagi setelah chdman
                            // selesai; bebaskan sebelum CHD disalin ke output.
                            logger.log("Menghapus salinan ISO dari cache...");
                            deleteQuietly(isoCache, logger);
                        }
                    }, logger, token);
        } finally {
            deleteQuietly(isoCache, logger);
        }
    }

    private static boolean isImgName(String name) {
        return name != null
                && name.toLowerCase(java.util.Locale.US).endsWith(".img");
    }

    /**
     * Konversi game CD dari pasangan .cue + .bin. File .bin dicari otomatis
     * di folder yang sama dengan .cue.
     */
    public static Uri convertCue(final Context context, final Uri cueUri,
                                 final List<Uri> selected,
                                 final Uri outputTree, final String mediaRelativePath,
                                 final boolean verify, final int compressionPreset,
                                 final Logger logger,
                                 final CancelToken cancelToken)
            throws Exception {
        final CancelToken token = token(cancelToken);
        if (outputTree == null && mediaRelativePath == null) {
            throw new IOException("Folder output belum dipilih");
        }

        File binary = prepare(context, logger);
        String cueName = displayName(context, cueUri);
        if (cueName == null
                || !cueName.toLowerCase(java.util.Locale.US).endsWith(".cue")) {
            throw new IOException("Bukan file .cue: " + cueName);
        }

        List<String> binNames = cueBinNames(context, cueUri);
        if (binNames.isEmpty()) {
            throw new IOException("File .cue tidak menyebut file BIN. "
                    + "Periksa isi .cue (baris FILE \"...bin\" BINARY).");
        }

        List<Uri> binUris = new ArrayList<Uri>();
        List<Uri> selectedBins = selectedBinUris(context, selected);
        long total = 0;
        for (String binName : binNames) {
            // Prioritaskan BIN yang ikut dipilih user, lalu cari di folder .cue.
            Uri binUri = findSelectedBin(context, selected, binName);
            if (binUri == null) {
                binUri = OutputFolder.findSibling(context, cueUri, binName);
            }
            // Fallback umum: CUE menyebut nama BIN yang tidak sama dengan nama
            // file sebenarnya (sering terjadi pada dump yang di-rename). Jika
            // jumlah BIN yang direferensikan cocok dengan BIN yang dipilih,
            // pakai BIN pilihan user sesuai urutan.
            if (binUri == null && selectedBins.size() == binNames.size()) {
                int idx = binNames.indexOf(binName);
                if (idx >= 0 && idx < selectedBins.size()) {
                    binUri = selectedBins.get(idx);
                    logger.log("Nama BIN di CUE tidak cocok; memakai file yang dipilih: "
                            + displayName(context, binUri));
                }
            }
            // Fallback terakhir untuk CUE 1-track: jika hanya ada satu BIN di
            // pilihan user, pakai itu.
            if (binUri == null && binNames.size() == 1 && selectedBins.size() == 1) {
                binUri = selectedBins.get(0);
                logger.log("Nama BIN di CUE tidak cocok; memakai file yang dipilih: "
                        + displayName(context, binUri));
            }
            if (binUri == null) {
                throw new IOException("File BIN '" + binName + "' tidak ditemukan. "
                        + "Pilih .cue bersama .bin-nya, atau taruh keduanya di folder "
                        + "yang sama. (Nama file BIN di CUE harus sama, atau pilih "
                        + "pasangan .cue+.bin sekaligus.)");
            }
            binUris.add(binUri);
            total += fileSize(context, binUri);
        }
        checkCacheSpace(context, total);
        checkCancelled(token);

        File work = new File(context.getCacheDir(),
                "cue-" + System.currentTimeMillis() + "-" + sanitize(cueName));
        if (!work.mkdirs() && !work.isDirectory()) {
            throw new IOException("Gagal membuat folder cache: " + work.getAbsolutePath());
        }
        final File workDir = work;
        try {
            // Nama cache harus unik: "Track 1.bin" dan "Track_1.bin" sama-sama
            // menjadi "Track_1.bin" setelah sanitize dan bisa saling menimpa.
            Map<String, String> cacheNames = new LinkedHashMap<String, String>();
            for (int i = 0; i < binNames.size(); i++) {
                cacheNames.put(binNames.get(i),
                        String.format(java.util.Locale.US, "bin_%02d.bin", i));
            }

            logger.log("CUE: " + cueName + " (" + binNames.size() + " file BIN)");
            for (int i = 0; i < binNames.size(); i++) {
                String binName = binNames.get(i);
                File binCache = new File(work, cacheNames.get(binName));
                logger.log("Menyalin BIN " + (i + 1) + "/" + binNames.size() + ": " + binName);
                copyUriToFile(context, binUris.get(i), binCache, logger, token);
            }

            String cueText = readText(context, cueUri);
            cueText = rewriteCueFileNames(cueText, cacheNames);
            File cueCache = new File(work, sanitize(cueName));
            writeText(cueCache, cueText);

            return runChd(context, binary, cueCache, cueCache.getAbsolutePath(), null,
                    cueCache.getName(), cueName, total, "createcd",
                    outputTree, mediaRelativePath, verify, compressionPreset,
                    new Runnable() {
                        @Override
                        public void run() {
                            // BIN sementara tidak dipakai lagi setelah chdman
                            // selesai; bebaskan sebelum CHD disalin ke output.
                            logger.log("Menghapus cache BIN dari cache...");
                            deleteDirQuietly(workDir, logger);
                        }
                    }, logger, token);
        } finally {
            deleteDirQuietly(work, logger);
        }
    }

    /**
     * Kumpulkan file sumber CUE + BIN yang benar-benar dipakai konversi.
     * Dipakai untuk menawarkan hapus sumber setelah konversi berhasil.
     */
    public static List<Uri> cueSourceUris(Context context, Uri cueUri, List<Uri> selected) {
        List<Uri> sources = new ArrayList<Uri>();
        if (cueUri != null) {
            sources.add(cueUri);
        }
        try {
            for (String binName : cueBinNames(context, cueUri)) {
                Uri binUri = findSelectedBin(context, selected, binName);
                if (binUri == null) {
                    binUri = OutputFolder.findSibling(context, cueUri, binName);
                }
                if (binUri != null && !sources.contains(binUri)) {
                    sources.add(binUri);
                }
            }
        } catch (Throwable ignored) {
        }
        return sources;
    }

    /** Ganti nama file di baris FILE CUE dengan nama cache yang unik. */
    private static String rewriteCueFileNames(String cueText,
                                              Map<String, String> cacheNames) {
        Pattern pattern = Pattern.compile("(?im)^(\\s*FILE\\s+)(?:\"([^\"]+)\"|(\\S+))");
        Matcher matcher = pattern.matcher(cueText);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String original = matcher.group(2) != null
                    ? matcher.group(2) : matcher.group(3);
            String cached = cacheNames.get(original);
            if (cached == null && original != null) {
                for (Map.Entry<String, String> entry : cacheNames.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase(original)) {
                        cached = entry.getValue();
                        break;
                    }
                }
            }
            String replacement = cached == null
                    ? matcher.group(0)
                    : matcher.group(1) + "\"" + cached + "\"";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Ambil semua URI .bin/.iso data track yang dipilih user (urutan seleksi). */
    private static List<Uri> selectedBinUris(Context context, List<Uri> selected) {
        List<Uri> out = new ArrayList<Uri>();
        if (selected == null) {
            return out;
        }
        for (Uri uri : selected) {
            if (uri == null) {
                continue;
            }
            String name = displayName(context, uri);
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(java.util.Locale.US);
            if (lower.endsWith(".bin") || lower.endsWith(".img") || lower.endsWith(".iso")) {
                out.add(uri);
            }
        }
        return out;
    }

    /** Cari BIN berdasarkan nama di antara URI yang dipilih user. */
    private static Uri findSelectedBin(Context context, List<Uri> selected, String binName) {
        if (selected == null || binName == null) {
            return null;
        }
        String wanted = baseFileName(binName);
        for (Uri uri : selected) {
            if (uri == null) {
                continue;
            }
            String name = displayName(context, uri);
            if (name != null && wanted.equalsIgnoreCase(baseFileName(name))) {
                return uri;
            }
        }
        return null;
    }

    private static String baseFileName(String path) {
        if (path == null) {
            return "";
        }
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static CancelToken token(CancelToken cancelToken) {
        return cancelToken == null ? new CancelToken() {
            @Override public boolean isCancelled() { return false; }
            @Override public void setProcess(Process process) { }
        } : cancelToken;
    }

    /**
     * Default 4 thread: ponsel sering melaporkan 8 core tetapi thermal
     * throttling membuat 8 thread justru lebih lambat. User bisa memilih
     * 2/4/8 lewat opsi lanjutan (0 = otomatis).
     */
    private static int configuredThreads(Context context) {
        int configured = 0;
        try {
            configured = context.getSharedPreferences("ps2chdtool_settings",
                    Context.MODE_PRIVATE).getInt("compressionThreads", 0);
        } catch (Throwable ignored) {
        }
        int threads = configured > 0
                ? configured
                : Math.min(4, Runtime.getRuntime().availableProcessors());
        return Math.max(1, Math.min(8, threads));
    }

    private static void checkCacheSpace(Context context, long inputSize) throws IOException {
        long cacheAvail = context.getCacheDir().getUsableSpace();
        // Cache hanya perlu menampung salinan input + ruang awal untuk CHD.
        // Pertumbuhan CHD dipantau saat kompresi agar storage tidak penuh.
        long cacheNeed = inputSize > 0
                ? inputSize + 256L * 1024L * 1024L : 0;
        if (inputSize > 0 && cacheAvail > 0 && cacheAvail < cacheNeed) {
            throw new IOException("Ruang cache tidak cukup. Butuh ~"
                    + (cacheNeed / (1024L*1024L)) + " MiB, tersedia "
                    + (cacheAvail / (1024L*1024L)) + " MiB.");
        }
    }

    private static Uri runChd(Context context, File binary, File inputCache,
                              String inputPath, String stdinSource, String inputName,
                              String displayName, long inputSize, String chdMode,
                              Uri outputTree, String mediaRelativePath,
                              boolean verify, int compressionPreset,
                              Runnable releaseInput,
                              final Logger logger, final CancelToken token) throws Exception {
        File directOutEarly = tryResolveDirectOutputFile(context, outputTree, mediaRelativePath, baseOutputName(displayName) + ".chd", logger);
        File chdCache;
        if (directOutEarly != null) {
            // Tulis CHD sementara di folder output yang sama agar bisa rename (tanpa copy hasil).
            File parent = directOutEarly.getParentFile();
            chdCache = new File(parent, ".tmp_" + directOutEarly.getName() + "." + System.currentTimeMillis());
            logger.log("CHD sementara di folder output (rename, tanpa copy hasil): " + chdCache.getAbsolutePath());
        } else {
            chdCache = new File(context.getCacheDir(),
                    sanitize(displayName) + ".chd.tmp." + System.currentTimeMillis());
        }
        File tempCue = null;
        long startedAt = System.currentTimeMillis();
        try {
            checkCancelled(token);
            logger.log("chdman: " + binary.getAbsolutePath());
            logger.log("Input: " + inputPath);
            logger.log("CHD sementara: " + chdCache.getAbsolutePath());
            if (outputTree != null) {
                logger.log("Folder output: " + OutputFolder.describe(context, outputTree));
            } else {
                logger.log("Folder output: /sdcard/"
                        + OutputFolder.mediaStoreRelativePath(mediaRelativePath)
                        + " (MediaStore)");
            }
            logger.log("Menjalankan: chdman " + chdMode + " ...");

            // createcd tidak bisa membaca ISO mentah (0 track -> nan%).
            // Untuk CD berupa .iso/.img, buat CUE sementara agar track terdeteksi.
            String chdInput = inputPath;
            if ("createcd".equals(chdMode) && !isCueLike(displayName)) {
                if (stdinSource != null) {
                    tempCue = writeSyntheticCueForStdin(context, displayName, logger);
                    // chdman menempelkan folder CUE ke isi FILE di dalam CUE.
                    // Nama saja + working directory cache membuat
                    // FILE "/proc/self/fd/0" tidak berubah menjadi path cache.
                    chdInput = tempCue.getName();
                } else {
                    if (inputCache == null) {
                        throw new IOException("Input CD harus lewat cache untuk membuat CUE.");
                    }
                    tempCue = writeSyntheticCue(inputCache, displayName, inputSize, logger);
                    chdInput = tempCue.getAbsolutePath();
                }
            }
            logger.log("Input chdman: " + chdInput);

            File libDir = binary.getParentFile();
            List<String> command = new ArrayList<String>();
            command.add(binary.getAbsolutePath());
            command.add(chdMode);
            command.add("-i");
            command.add(chdInput);
            command.add("-o");
            command.add(chdCache.getAbsolutePath());
            command.add("-f");
            if (compressionPreset != COMPRESS_SMALL) {
                String codec = compressionCodec(chdMode, compressionPreset);
                command.add("-c");
                command.add(codec);
                logger.log("Kompresi " + compressionPresetName(compressionPreset)
                        + ": " + codec);
            } else {
                // Preset kecil memakai default chdman (LZMA + zlib + huff + flac).
                logger.log("Kompresi kecil: default chdman (paling kecil, paling lambat)");
            }
            int threads = configuredThreads(context);
            command.add("-np");
            command.add(String.valueOf(threads));
            logger.log("Compression threads: " + threads);

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.environment().put("LD_LIBRARY_PATH", libDir.getAbsolutePath());
            if (stdinSource != null) {
                // Dibuka oleh proses induk, lalu di-dup menjadi stdin anak.
                pb.redirectInput(ProcessBuilder.Redirect.from(new File(stdinSource)));
                // CUE stdin dipanggil dengan nama relatif, jadi cwd harus
                // folder tempat CUE itu dibuat.
                pb.directory(tempCue != null
                        ? tempCue.getParentFile() : context.getCacheDir());
            }

                Process process;
            try {
                process = pb.start();
            } catch (IOException e) {
                // Android menolak membuka ulang /proc/self/fd/N bila file
                // berasal dari volume yang tidak bisa diakses langsung
                // (mis. ISO di flashdisk lewat SAF). Salin ke cache saja.
                if (stdinSource != null) {
                    throw new DirectInputException(
                            "Akses langsung ke ISO gagal (" + e.getMessage() + ").");
                }
                throw e;
            }
            token.setProcess(process);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()));
            String line;
            boolean directInputFailed = false;
            long lastSpaceCheck = 0L;
            ProcessLogThrottle throttle = new ProcessLogThrottle();
            try {
                while ((line = reader.readLine()) != null) {
                    if (token.isCancelled()) {
                        process.destroy();
                        throw new CancelledException("Konversi dibatalkan oleh user.");
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastSpaceCheck >= 1000L) {
                        lastSpaceCheck = now;
                        long free = context.getCacheDir().getUsableSpace();
                        if (free > 0 && free < CACHE_RESERVE_BYTES) {
                            process.destroy();
                            throw new IOException("Ruang cache hampir habis (tersisa "
                                    + (free / (1024L * 1024L)) + " MiB). Konversi "
                                    + "dihentikan agar storage tidak penuh.");
                        }
                    }
                    String cleaned = line.replace('\r', ' ').trim();
                    if (cleaned.length() == 0) {
                        continue;
                    }
                    if (cleaned.contains("Unable to open input file")
                            || cleaned.contains("Error parsing input file")) {
                        directInputFailed = true;
                    }
                    if (throttle.shouldLog(cleaned, now)) {
                        logger.log("chdman> " + cleaned);
                    }
                }
            } catch (CancelledException e) {
                throw e;
            } catch (java.io.IOException e) {
                // destroy() menutup stream; itu bagian dari pembatalan, bukan gagal.
                if (token.isCancelled()) {
                    process.destroy();
                    throw new CancelledException("Konversi dibatalkan oleh user.");
                }
                throw e;
            } finally {
                try { reader.close(); } catch (Throwable ignored) {}
            }

            int code = process.waitFor();
            token.setProcess(null);
            if (token.isCancelled()) {
                throw new CancelledException("Konversi dibatalkan oleh user.");
            }
            if (code != 0) {
                if (stdinSource != null && directInputFailed) {
                    throw new DirectInputException(
                            "Akses langsung ke ISO gagal (input tidak terbaca).");
                }
                throw new IOException("chdman keluar dengan kode " + code);
            }
            if (!chdCache.exists() || chdCache.length() == 0) {
                throw new IOException("File CHD sementara tidak dibuat atau kosong");
            }
            long chdDoneAt = System.currentTimeMillis();

            // Jangan pernah menyimpan CHD dengan 0 track / 0 hunks.
            inspectChd(binary, chdCache, logger, token);

            if (verify) {
                verifyChd(binary, chdCache, logger, token);
            }
            long checkDoneAt = System.currentTimeMillis();

            // Sumber sementara tidak diperlukan lagi. Bebaskan sekarang agar
            // ruang untuk menyalin CHD ke folder output tersedia.
            if (releaseInput != null) {
                try {
                    releaseInput.run();
                } catch (Throwable t) {
                    logger.log("WARNING: gagal hapus input cache: " + t);
                }
            }

            // Coba tulis langsung ke path nyata (tanpa copy cache->tujuan).
            File directOut = tryResolveDirectOutputFile(context, outputTree, mediaRelativePath, baseOutputName(displayName) + ".chd", logger);
            Uri dest;
            long exportDoneAt;
            // Jika CHD temp sudah dibuat di folder output yang sama, pakai langsung (rename atomik).
            if (directOut == null && directOutEarly != null && chdCache.exists()
                    && chdCache.getParentFile() != null
                    && directOutEarly.getParentFile() != null
                    && chdCache.getParentFile().getAbsolutePath().equals(directOutEarly.getParentFile().getAbsolutePath())) {
                directOut = directOutEarly;
            }
            if (directOut != null) {
                checkCancelled(token);
                // Jika temp sudah di folder output yang sama, space check kurang relevan (sudah tertulis).
                if (!chdCache.getAbsolutePath().equals(directOut.getAbsolutePath())
                        && !(chdCache.getParentFile() != null && directOut.getParentFile() != null
                        && chdCache.getParentFile().getAbsolutePath().equals(directOut.getParentFile().getAbsolutePath()))) {
                    String spaceError = StorageGuard.checkDestinationSpace(context, chdCache.length(), outputTree);
                    if (spaceError != null) {
                        deleteQuietly(directOut, logger);
                        throw new IOException(spaceError);
                    }
                }
                // Pindahkan/salin lokal (tanpa lewat MediaStore stream)
                logger.log("Menyimpan langsung ke: " + directOut.getAbsolutePath());
                boolean moved = chdCache.getAbsolutePath().equals(directOut.getAbsolutePath());
                if (!moved) {
                    moved = chdCache.renameTo(directOut);
                }
                if (!moved) {
                    copyFileLocal(chdCache, directOut, logger, token);
                } else {
                    logger.log("CHD dipindahkan (rename) tanpa copy.");
                }
                exportDoneAt = System.currentTimeMillis();
                if (outputTree == null && mediaRelativePath != null) {
                    dest = scanToMediaStore(context, directOut, mediaRelativePath,
                            OutputFolder.mimeFor(directOut.getName()), logger);
                } else {
                    dest = Uri.fromFile(directOut);
                }
                logger.log("HASIL AKHIR: " + directOut.getName());
            } else {
                logger.log("Output tidak punya path nyata; CHD akan disalin ke tujuan (1x salin hasil).");
                if (outputTree != null) {
                    dest = createOutput(context, outputTree, displayName, logger);
                } else {
                    dest = createMediaOutput(context, mediaRelativePath, displayName, logger);
                }

                checkCancelled(token);
                String spaceError = StorageGuard.checkDestinationSpace(
                        context, chdCache.length(), outputTree);
                if (spaceError != null) {
                    throw new IOException(spaceError);
                }
                try {
                    ChdExporter.copy(context, chdCache, dest, new ChdExporter.Logger() {
                        @Override
                        public void log(String message) {
                            logger.log(message);
                        }
                    }, token);
                } catch (Exception e) {
                    // Jangan tinggalkan file parsial/kosong di tujuan.
                    deleteDocumentQuietly(context, dest, logger);
                    throw e;
                }
                clearPending(context, dest);
                exportDoneAt = System.currentTimeMillis();
                logger.log("HASIL AKHIR: " + OutputFolder.name(context, dest));
            }
            logger.log(String.format(java.util.Locale.US,
                    "Durasi: kompresi %.1f dtk, cek %.1f dtk, simpan %.1f dtk",
                    (chdDoneAt - startedAt) / 1000.0,
                    (checkDoneAt - chdDoneAt) / 1000.0,
                    (exportDoneAt - checkDoneAt) / 1000.0));
            return dest;
        } finally {
            deleteQuietly(tempCue, logger);
            deleteQuietly(chdCache, logger);
        }
    }

    private static boolean isCueLike(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.US);
        return lower.endsWith(".cue") || lower.endsWith(".gdi");
    }

    /**
     * Buat CUE sementara untuk ISO CD mentah. chdman createcd butuh deskripsi
     * track; tanpa ini input dianggap 0 track dan berhenti di nan%.
     */
    private static File writeSyntheticCue(File input, String displayName, long size,
                                          Logger logger) throws IOException {
        String base = input.getName();
        boolean img = displayName != null
                && displayName.toLowerCase(java.util.Locale.US).endsWith(".img");
        // Ukuran kelipatan 2352 belum tentu raw: 2352 * 128 juga habis dibagi
        // 2048. Cek pola sync CD di awal file sebelum memilih mode.
        boolean raw2352 = img && size > 0 && size % 2352L == 0
                && (hasCdSyncPattern(input) || size % 2048L != 0);
        String mode = raw2352 ? "MODE1/2352" : "MODE1/2048";
        File cue = new File(input.getParentFile(),
                sanitize(displayName) + ".auto." + System.currentTimeMillis() + ".cue");
        String text = "FILE \"" + base + "\" BINARY\n"
                + "  TRACK 01 " + mode + "\n"
                + "    INDEX 01 00:00:00\n";
        writeText(cue, text);
        logger.log("CUE otomatis: " + mode + " (input ISO CD tanpa .cue)");
        return cue;
    }

    /**
     * CUE untuk input ISO CD yang dibaca lewat stdin chdman. File sumber
     * ditunjuk sebagai /proc/self/fd/0 milik chdman sendiri.
     */
    private static File writeSyntheticCueForStdin(Context context, String displayName,
                                                  Logger logger) throws IOException {
        File dir = context.getCacheDir();
        File cue = new File(dir,
                sanitize(displayName) + ".stdin." + System.currentTimeMillis() + ".cue");
        String text = "FILE \"/proc/self/fd/0\" BINARY\n"
                + "  TRACK 01 MODE1/2048\n"
                + "    INDEX 01 00:00:00\n";
        writeText(cue, text);
        logger.log("CUE otomatis: MODE1/2048 (input ISO CD tanpa salin)");
        return cue;
    }

    /** Pola sync sektor CD raw 2352 byte: 00 FF FF FF FF FF FF FF FF FF FF 00. */
    private static boolean hasCdSyncPattern(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] head = new byte[12];
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            if (read < head.length || (head[0] & 0xFF) != 0) {
                return false;
            }
            for (int i = 1; i < 11; i++) {
                if ((head[i] & 0xFF) != 0xFF) {
                    return false;
                }
            }
            return (head[11] & 0xFF) == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Ambil daftar nama file BIN yang direferensikan oleh baris FILE di .cue. */
    private static List<String> cueBinNames(Context context, Uri cueUri) throws IOException {
        List<String> names = new ArrayList<String>();
        java.util.regex.Pattern quoted = java.util.regex.Pattern.compile(
                "(?i)^\\s*FILE\\s+\"([^\"]+)\"");
        java.util.regex.Pattern plain = java.util.regex.Pattern.compile(
                "(?i)^\\s*FILE\\s+(\\S+)");
        String text = readText(context, cueUri);
        String[] lines = text.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0 || line.startsWith(";") || line.startsWith("#")) {
                continue;
            }
            java.util.regex.Matcher q = quoted.matcher(line);
            java.util.regex.Matcher p = plain.matcher(line);
            String name = null;
            if (q.find()) {
                name = q.group(1);
            } else if (p.find()) {
                name = p.group(1);
            }
            if (name != null && name.length() > 0 && !names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    private static String readText(Context context, Uri uri) throws IOException {
        InputStream in = context.getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new IOException("Gagal membuka " + uri);
        }
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 4 * 1024 * 1024) {
                    throw new IOException("File teks terlalu besar: " + uri);
                }
            }
            return out.toString("UTF-8");
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    private static void writeText(File file, String text) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes("UTF-8"));
            out.flush();
        } finally {
            out.close();
        }
    }

    static void copyUriToFile(Context context, Uri uri, File out,
                              Logger logger, CancelToken token) throws IOException {
        copyUriToFile(context, uri, out, "Copy BIN: ", logger, token);
    }

    static String stripDuplicateSuffix(String name) {
        if (name == null) return null;
        String n = name.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*?)(\\s*\\(\\d+\\))\\s*$").matcher(n);
        if (m.matches()) {
            String base = m.group(1).trim();
            if (base.length() > 0) return base;
        }
        return n;
    }

    static Uri resolveReadableUri(Context context, Uri uri, String displayName, Logger logger) {
        // Coba URI asli dulu
        InputStream in = null;
        try {
            in = context.getContentResolver().openInputStream(uri);
            if (in != null) return uri;
        } catch (Throwable ignored) {
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
        }

        String stripped = stripDuplicateSuffix(displayName);
        String nameForPath = (stripped != null && stripped.length() > 0) ? stripped : displayName;
        if (nameForPath != null) nameForPath = nameForPath.trim();

        // 1) Cari sibling lewat Documents/MediaStore.
        if (stripped != null && stripped.length() > 0) {
            try {
                Uri alt = OutputFolder.findSibling(context, uri, stripped);
                if (alt != null && !alt.equals(uri)) {
                    InputStream in2 = null;
                    try {
                        in2 = context.getContentResolver().openInputStream(alt);
                        if (in2 != null) {
                            if (logger != null) logger.log("URI duplikat/stale terdeteksi; memakai file asli: " + stripped);
                            return alt;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try { if (in2 != null) in2.close(); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 2) Fallback path nyata umum (file hasil ekstrak/convert ada di sini).
        File local = resolveLocalReadableFile(context, uri, nameForPath, logger);
        if (local != null) {
            if (logger != null) logger.log("URI stale; memakai path nyata: " + local.getAbsolutePath());
            return Uri.fromFile(local);
        }

        // 3) Cari entri MediaStore Downloads lain dengan nama yang sama (bukan URI stale ini).
        try {
            if (nameForPath != null && nameForPath.length() > 0 && android.os.Build.VERSION.SDK_INT >= 29) {
                Uri coll = Uri.parse("content://media/external/downloads");
                String[] proj = new String[]{"_id", "_display_name", "_size"};
                Cursor c = context.getContentResolver().query(coll, proj,
                        "_display_name=?", new String[]{nameForPath}, null);
                if (c != null) {
                    try {
                        while (c.moveToNext()) {
                            long id = c.getLong(0);
                            Uri cand = android.content.ContentUris.withAppendedId(coll, id);
                            if (cand.equals(uri)) continue;
                            InputStream in4 = null;
                            try {
                                in4 = context.getContentResolver().openInputStream(cand);
                                if (in4 != null) {
                                    if (logger != null) logger.log("URI stale; memakai entri MediaStore lain: " + nameForPath);
                                    return cand;
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                try { if (in4 != null) in4.close(); } catch (Throwable ignored) {}
                            }
                        }
                    } finally {
                        c.close();
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (logger != null) logger.log("URI tidak bisa dibuka dan file asli tidak ditemukan otomatis: " + uri);
        return uri;
    }

    /**
     * Coba temukan file lokal nyata yang bisa dibaca. Ini penting untuk
     * menghindari copy cache: chdman bisa baca path biasa langsung.
     */
    static File resolveLocalReadableFile(Context context, Uri uri, String displayName, Logger logger) {
        try {
            if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null) {
                File f = new File(uri.getPath());
                if (f.isFile() && f.canRead() && f.length() > 0) return f;
            }
        } catch (Throwable ignored) {}

        String stripped = stripDuplicateSuffix(displayName);
        String nameForPath = (stripped != null && stripped.length() > 0) ? stripped : displayName;
        if (nameForPath != null) nameForPath = nameForPath.trim();

        // SAF/doc id -> path nyata (primary atau volume removable).
        try {
            if (uri != null && "content".equals(uri.getScheme())) {
                String docId = null;
                try { docId = android.provider.DocumentsContract.getDocumentId(uri); } catch (Throwable ignored) {}
                if (docId != null) {
                    int colon = docId.indexOf(':');
                    if (colon > 0) {
                        String vol = docId.substring(0, colon);
                        String rel = docId.substring(colon + 1);
                        File base = "primary".equalsIgnoreCase(vol)
                                ? new File("/storage/emulated/0")
                                : new File("/storage/" + vol);
                        if (base.exists()) {
                            File f = (rel == null || rel.length() == 0) ? base : new File(base, rel);
                            if (f.isFile() && f.canRead() && f.length() > 0) return f;
                        }
                    }
                }
                // path mentah dari URI (kadang berisi /primary:...)
                try {
                    String p = uri.getPath();
                    if (p != null) {
                        int idx = p.indexOf("/primary:");
                        if (idx >= 0) {
                            String rel = p.substring(idx + "/primary:".length());
                            File f = new File("/storage/emulated/0/" + rel);
                            if (f.isFile() && f.canRead() && f.length() > 0) return f;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        // Kandidat umum.
        try {
            java.util.ArrayList<String> candidates = new java.util.ArrayList<String>();
            if (nameForPath != null && nameForPath.length() > 0) {
                candidates.add("/storage/emulated/0/Download/PS2CHD/" + nameForPath);
                candidates.add("/storage/emulated/0/Download/" + nameForPath);
                candidates.add("/sdcard/Download/PS2CHD/" + nameForPath);
                candidates.add("/sdcard/Download/" + nameForPath);
            }
            for (String p : candidates) {
                File f = new File(p);
                if (f.isFile() && f.canRead() && f.length() > 0) return f;
            }
        } catch (Throwable ignored) {}

        return null;
    }

    static void copyUriToFile(Context context, Uri uri, File out, String label,
                              Logger logger, CancelToken token) throws IOException {
        final long total = fileSize(context, uri);
        InputStream rawIn = context.getContentResolver().openInputStream(uri);
        if (rawIn == null) {
            throw new IOException("Gagal membuka " + uri);
        }
        BufferedInputStream in = new BufferedInputStream(rawIn, 1024 * 1024);
        FileOutputStream fos = new FileOutputStream(out);
        BufferedOutputStream bos = new BufferedOutputStream(fos, 1024 * 1024);
        long copied = 0;
        try {
            final Logger l = logger;
            final CancelToken t = token;
            StreamCopy.Result r = StreamCopy.copy(in, bos, new byte[1024 * 1024], total,
                    label,
                    new StreamCopy.Logger() {
                        @Override
                        public void log(String message) {
                            l.log(message);
                        }
                    },
                    new StreamCopy.Cancel() {
                        @Override
                        public boolean isCancelled() {
                            return t != null && t.isCancelled();
                        }
                    },
                    "Konversi dibatalkan oleh user.");
            copied = r.copied;
        } finally {
            try { bos.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
        }
        if (copied == 0) {
            throw new IOException("File kosong: " + uri);
        }
    }

    private static void deleteDirQuietly(File dir, Logger logger) {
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

    /**
     * Cek cepat header CHD sebelum disalin ke output. Menangkap kasus CHD
     * terbentuk tapi tidak berisi track/data (logical size 0 / 0 hunks).
     */
    private static void inspectChd(File binary, File chd, Logger logger,
                                   CancelToken token) throws Exception {
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add("info");
        command.add("-i");
        command.add(chd.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", binary.getParentFile().getAbsolutePath());

        Process process = pb.start();
        token.setProcess(process);
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        long logical = -1;
        long hunks = -1;
        boolean hasMetadata = false;
        String line;
        try {
            while ((line = reader.readLine()) != null) {
                checkCancelled(token);
                String cleaned = line.replace('\r', ' ').trim();
                if (cleaned.startsWith("Logical size:")) {
                    logical = parseNumber(cleaned.substring("Logical size:".length()));
                } else if (cleaned.startsWith("Total Hunks:")) {
                    hunks = parseNumber(cleaned.substring("Total Hunks:".length()));
                } else if (cleaned.contains("Tag='")) {
                    hasMetadata = true;
                }
            }
        } catch (CancelledException e) {
            process.destroy();
            throw e;
        } catch (java.io.IOException e) {
            if (token.isCancelled()) {
                process.destroy();
                throw new CancelledException("Pemeriksaan CHD dibatalkan oleh user.");
            }
            throw e;
        } finally {
            try { reader.close(); } catch (Throwable ignored) {}
        }
        int code = process.waitFor();
        token.setProcess(null);
        checkCancelled(token);
        if (code != 0) {
            throw new IOException("chdman info gagal dengan kode " + code);
        }
        if (logical <= 0 || hunks <= 0) {
            throw new IOException("CHD tidak valid: logical size " + logical
                    + ", hunks " + hunks + ". Kemungkinan mode media salah.");
        }
        logger.log("CHD diperiksa: " + hunks + " hunks, "
                + (logical / (1024L * 1024L)) + " MiB logical"
                + (hasMetadata ? " (metadata track ada)" : ""));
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

    private static void verifyChd(File binary, File chdCache, Logger logger,
                                  CancelToken token) throws Exception {
        logger.log("Verifikasi CHD: chdman verify ...");
        List<String> command = new ArrayList<String>();
        command.add(binary.getAbsolutePath());
        command.add("verify");
        command.add("-i");
        command.add(chdCache.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        pb.environment().put("LD_LIBRARY_PATH", binary.getParentFile().getAbsolutePath());

        Process process = pb.start();
        token.setProcess(process);
        BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
        String line;
        ProcessLogThrottle throttle = new ProcessLogThrottle();
        try {
            while ((line = reader.readLine()) != null) {
                if (token.isCancelled()) {
                    process.destroy();
                    throw new CancelledException("Verifikasi dibatalkan oleh user.");
                }
                String cleaned = line.replace('\r', ' ').trim();
                if (cleaned.length() > 0 && throttle.shouldLog(cleaned,
                        System.currentTimeMillis())) {
                    logger.log("verify> " + cleaned);
                }
            }
        } finally {
            try { reader.close(); } catch (Throwable ignored) {}
        }
        int code = process.waitFor();
        token.setProcess(null);
        if (token.isCancelled()) {
            throw new CancelledException("Verifikasi dibatalkan oleh user.");
        }
        if (code != 0) {
            throw new IOException("chdman verify gagal dengan kode " + code);
        }
        logger.log("Verifikasi CHD OK.");
    }

    /** mediaType: 0 otomatis, 1 CD, 2 DVD. */
    private static String chooseChdMode(int mediaType, long isoSize) {
        if (mediaType == 1) {
            return "createcd";
        }
        if (mediaType == 2) {
            return "createdvd";
        }
        // PS2 CD maksimal ~700 MiB; di atas itu dianggap DVD.
        return isoSize > 700L * 1024L * 1024L ? "createdvd" : "createcd";
    }

    /**
     * Pilih codec chdman sesuai preset. Satu codec di preset cepat jauh lebih
     * cepat daripada daftar beberapa codec, karena chdman mencoba SEMUA codec
     * untuk setiap hunk lalu memilih hasil terkecil.
     */
    private static String compressionCodec(String chdMode, int preset) {
        boolean dvd = "createdvd".equals(chdMode);
        switch (preset) {
            case COMPRESS_FAST:
                return dvd ? "zlib" : "cdzl";
            case COMPRESS_BALANCED:
                return dvd ? "lzma" : "cdzl,cdfl";
            case COMPRESS_SMALL:
            default:
                return dvd ? "lzma,zlib,huff,flac" : "cdlz,cdzl,cdfl";
        }
    }

    static String compressionPresetName(int preset) {
        switch (preset) {
            case COMPRESS_FAST:
                return "cepat";
            case COMPRESS_BALANCED:
                return "seimbang";
            case COMPRESS_SMALL:
            default:
                return "kecil";
        }
    }

    static File prepare(Context context, Logger logger) throws IOException {
        String nativeDir = context.getApplicationInfo().nativeLibraryDir;
        logger.log("Native lib dir: " + nativeDir);

        // files/ tidak selalu mengizinkan execve(); nativeLibraryDir selalu ijin.
        File binary = new File(nativeDir, "libchdman.so");
        if (!binary.exists()) {
            throw new IOException("libchdman.so tidak ditemukan di " + nativeDir);
        }
        if (!binary.canExecute() && !binary.setExecutable(true, false)) {
            throw new IOException("Gagal chmod +x libchdman.so");
        }
        return binary;
    }

    /**
     * Simpan ke shared storage lewat MediaStore. Tidak butuh izin folder SAF,
     * jadi bisa otomatis ke folder ISO di storage internal.
     */
    private static Uri createMediaOutput(Context context, String relativePath,
                                         String displayName, Logger logger)
            throws Exception {
        return createMediaOutput(context, relativePath, displayName, ".chd", logger);
    }

    static Uri createMediaOutput(Context context, String relativePath,
                                 String displayName, String extension, Logger logger)
            throws Exception {
        String base = baseOutputName(displayName);
        if (android.os.Build.VERSION.SDK_INT < 29) {
            throw new IOException("Output otomatis lewat MediaStore membutuhkan "
                    + "Android 10 (API 29) atau lebih baru. Pilih folder output dulu.");
        }

        // Collection Downloads hanya menerima path di bawah "Download/".
        String storePath = OutputFolder.mediaStoreRelativePath(relativePath);
        if (relativePath != null && !storePath.equals(relativePath)) {
            logger.log("MediaStore: output disesuaikan ke /sdcard/" + storePath);
        }

        Uri downloads = Uri.parse("content://media/external/downloads");
        Throwable lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = attempt == 0
                    ? base + extension
                    : base + "_" + attempt + extension;
            String[] mimes = new String[]{OutputFolder.mimeFor(candidate),
                    "application/octet-stream"};
            for (String mime : mimes) {
                ContentValues values = new ContentValues();
                values.put("_display_name", candidate);
                values.put("mime_type", mime);
                values.put("relative_path", storePath);
                values.put("is_pending", 1);
                try {
                    Uri uri = context.getContentResolver().insert(downloads, values);
                    if (uri == null) {
                        throw new IOException("MediaStore insert mengembalikan URI kosong");
                    }
                    logger.log("File output dibuat (MediaStore): " + candidate
                            + " (" + mime + ")");
                    return uri;
                } catch (Throwable e) {
                    lastError = e;
                    if (attempt == 0) {
                        logger.log("Detail MediaStore: " + e);
                    }
                }
            }
        }
        throw new IOException("Gagal membuat file CHD via MediaStore di /sdcard/"
                + storePath, lastError);
    }

    static void deleteDocumentQuietly(Context context, Uri uri, Logger logger) {
        if (uri == null) {
            return;
        }
        boolean deleted = false;
        try {
            deleted = android.provider.DocumentsContract.deleteDocument(
                    context.getContentResolver(), uri);
        } catch (Throwable ignored) {
            // Bukan document URI atau provider menolak; coba ContentResolver.
        }
        if (!deleted) {
            try {
                context.getContentResolver().delete(uri, null, null);
                deleted = true;
            } catch (Throwable t) {
                logger.log("WARNING: gagal hapus file parsial: " + t);
            }
        }
        if (deleted) {
            logger.log("File tujuan parsial dihapus: " + uri);
        }
    }

    static void clearPending(Context context, Uri uri) {
        try {
            ContentValues values = new ContentValues();
            values.put("is_pending", 0);
            context.getContentResolver().update(uri, values, null, null);
        } catch (Throwable ignored) {
        }
    }

    private static Uri createOutput(Context context, Uri tree, String displayName, Logger logger)
            throws Exception {
        return createOutput(context, tree, displayName, ".chd", logger);
    }

    static Uri createOutput(Context context, Uri tree, String displayName,
                            String extension, Logger logger) throws Exception {
        String base = baseOutputName(displayName);
        Throwable lastError = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            String candidate = attempt == 0
                    ? base + extension
                    : base + "_" + attempt + extension;
            try {
                Uri uri = OutputFolder.createDocument(context, tree, candidate);
                if (uri == null) {
                    throw new IOException("Provider mengembalikan URI kosong untuk " + candidate);
                }
                logger.log("File output dibuat: " + OutputFolder.name(context, uri));
                return uri;
            } catch (Throwable e) {
                lastError = e;
                // Detail hanya sekali supaya log tidak banjir.
                if (attempt == 0) {
                    logger.log("Detail gagal buat file: " + e);
                }
            }
        }
        throw new IOException("Gagal membuat file " + extension + " di folder output", lastError);
    }

    static String baseOutputName(String displayName) {
        String base = sanitize(displayName);
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        return base.length() == 0 ? "game" : base;
    }

    static void checkCancelled(CancelToken token) throws CancelledException {
        if (token != null && token.isCancelled()) {
            throw new CancelledException("Konversi dibatalkan oleh user.");
        }
    }

    private static File copyToCache(Context context, Uri uri, String displayName, Logger logger, CancelToken token)
            throws IOException {
        uri = resolveReadableUri(context, uri, displayName, logger);
        File dir = context.getCacheDir();
        File out = new File(dir, sanitize(stripDuplicateSuffix(displayName)) + ".input." + System.currentTimeMillis());
        final long total = fileSize(context, uri);

        logger.log("Menyalin ISO ke cache: " + out.getAbsolutePath());
        if (total > 0) {
            logger.log("Ukuran ISO: " + total + " byte ("
                    + (total / (1024L * 1024L)) + " MiB)");
        } else {
            logger.log("Ukuran ISO tidak diketahui, menyalin saja.");
        }

        InputStream rawIn = null;
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                rawIn = new FileInputStream(new File(uri.getPath()));
            } else {
                rawIn = context.getContentResolver().openInputStream(uri);
            }
        } catch (Throwable t) {
            throw new IOException("Gagal membuka ISO: " + t + " (uri=" + uri + ")", t);
        }
        if (rawIn == null) {
            throw new IOException("Gagal membuka InputStream URI: " + uri);
        }
        BufferedInputStream in = new BufferedInputStream(rawIn, 1024 * 1024);
        FileOutputStream fos = new FileOutputStream(out);
        BufferedOutputStream bos = new BufferedOutputStream(fos, 1024 * 1024);
        try {
            final Logger l = logger;
            final CancelToken tk = token;
            StreamCopy.copy(in, bos, new byte[1024 * 1024], total,
                    "Copy ISO: ",
                    new StreamCopy.Logger() {
                        @Override
                        public void log(String message) {
                            l.log(message);
                        }
                    },
                    new StreamCopy.Cancel() {
                        @Override
                        public boolean isCancelled() {
                            return tk != null && tk.isCancelled();
                        }
                    },
                    "Konversi dibatalkan oleh user.");
        } finally {
            try { bos.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
        }

        if (out.length() == 0) {
            throw new IOException("File ISO kosong setelah disalin");
        }
        logger.log("Copy ISO selesai: " + out.length() + " byte");
        return out;
    }

    static File tryResolveDirectOutputFile(Context context, Uri outputTree,
                                            String mediaRelativePath,
                                            String fileName,
                                            Logger logger) {
        try {
            if (outputTree != null && "file".equals(outputTree.getScheme())) {
                File dir = new File(outputTree.getPath());
                if (dir.isDirectory() && dir.canWrite()) {
                    File f = uniqueFile(dir, fileName);
                    logger.log("Output langsung ke path: " + f.getAbsolutePath());
                    return f;
                }
            }
            // SAF tree (termasuk flashdisk) -> coba petakan ke path nyata jika bisa ditulis.
            if (outputTree != null && "content".equals(outputTree.getScheme())) {
                File dir = safTreeToFile(outputTree);
                if (dir != null && dir.isDirectory() && dir.canWrite()) {
                    File f = uniqueFile(dir, fileName);
                    logger.log("Output langsung ke path: " + f.getAbsolutePath());
                    return f;
                }
            }
            if (outputTree == null && mediaRelativePath != null) {
                String rel = OutputFolder.mediaStoreRelativePath(mediaRelativePath);
                File dir = new File("/storage/emulated/0/" + rel);
                if (!dir.exists()) dir.mkdirs();
                if (dir.isDirectory() && dir.canWrite()) {
                    File f = uniqueFile(dir, fileName);
                    logger.log("Output langsung ke path: " + f.getAbsolutePath());
                    return f;
                }
            }
        } catch (Throwable t) {
            logger.log("Path langsung tidak tersedia: " + t);
        }
        return null;
    }

    static File safTreeToFile(Uri tree) {
        try {
            String docId = null;
            try { docId = android.provider.DocumentsContract.getTreeDocumentId(tree); } catch (Throwable ignored) {}
            if (docId == null) return null;
            // "primary:Download/PS2CHD" or "XXXX-XXXX:Folder"
            int colon = docId.indexOf(':');
            if (colon < 0) return null;
            String vol = docId.substring(0, colon);
            String rel = docId.substring(colon + 1);
            File base;
            if ("primary".equalsIgnoreCase(vol)) {
                base = new File("/storage/emulated/0");
            } else {
                base = new File("/storage/" + vol);
                if (!base.exists()) {
                    // beberapa device mount di /mnt/media_rw/<vol> (tidak writable langsung), skip
                    return null;
                }
            }
            File dir = (rel == null || rel.length() == 0) ? base : new File(base, rel);
            return dir;
        } catch (Throwable t) {
            return null;
        }
    }

    static File uniqueFile(File dir, String fileName) {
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

    static Uri scanToMediaStore(Context context, File file, String relativePath,
                                String mime, Logger logger) {
        final Uri[] scanned = new Uri[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        try {
            android.media.MediaScannerConnection.scanFile(context,
                    new String[]{file.getAbsolutePath()}, new String[]{mime},
                    new android.media.MediaScannerConnection.OnScanCompletedListener() {
                        @Override
                        public void onScanCompleted(String path, Uri uri) {
                            scanned[0] = uri;
                            latch.countDown();
                        }
                    });
            // Tunggu sebentar agar URI MediaStore siap dipakai aplikasi lain.
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
            logger.log("MediaStore scan diminta: " + file.getName()
                    + (scanned[0] != null ? " -> " + scanned[0] : " (URI belum tersedia)"));
        } catch (Throwable t) {
            logger.log("MediaStore scan skipped: " + t);
        }
        if (scanned[0] != null) return scanned[0];
        return Uri.fromFile(file);
    }

    private static void copyFileLocal(File src, File dst, Logger logger, CancelToken token) throws Exception {
        BufferedInputStream in = null;
        BufferedOutputStream out = null;
        FileOutputStream fos = null;
        try {
            in = new BufferedInputStream(new FileInputStream(src), 1024 * 1024);
            fos = new FileOutputStream(dst);
            out = new BufferedOutputStream(fos, 1024 * 1024);
            final long total = src.length();
            final Logger l = logger;
            final CancelToken tk = token;
            StreamCopy.copy(in, out, new byte[1024 * 1024], total,
                    "Salin CHD: ",
                    new StreamCopy.Logger() {
                        @Override
                        public void log(String message) {
                            l.log(message);
                        }
                    },
                    new StreamCopy.Cancel() {
                        @Override
                        public boolean isCancelled() {
                            return tk != null && tk.isCancelled();
                        }
                    },
                    "Dibatalkan.");
            try { fos.getFD().sync(); } catch (Throwable ignored) {}
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
        }
    }

    private static void deleteQuietly(File file, Logger logger) {
        if (file == null || !file.exists()) {
            return;
        }
        if (!file.delete()) {
            logger.log("WARNING: gagal hapus cache: " + file.getAbsolutePath());
        }
    }

    static String displayName(Context context, Uri uri) {
        if (uri != null && "file".equals(uri.getScheme())) {
            String path = uri.getPath();
            if (path != null) {
                int slash = path.lastIndexOf('/');
                String name = slash >= 0 ? path.substring(slash + 1) : path;
                if (name.length() > 0) {
                    return name;
                }
            }
        }
        String[] projection = new String[]{OpenableColumns.DISPLAY_NAME};
        Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null);
        if (cursor == null) {
            return "game";
        }
        try {
            if (cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String value = cursor.getString(index);
                    if (value != null && value.length() > 0) {
                        return value;
                    }
                }
            }
        } finally {
            cursor.close();
        }
        return "game";
    }

    static long fileSize(Context context, Uri uri) {
        if (uri != null && "file".equals(uri.getScheme()) && uri.getPath() != null) {
            File file = new File(uri.getPath());
            return file.isFile() ? file.length() : -1;
        }
        String[] projection = new String[]{OpenableColumns.SIZE};
        Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null);
        if (cursor == null) {
            return -1;
        }
        try {
            if (cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        } finally {
            cursor.close();
        }
        return -1;
    }

    static String sanitize(String name) {
        if (name == null || name.length() == 0) {
            return "game";
        }
        String result = name.replaceAll("[^A-Za-z0-9._-]", "_");
        // Hindari nama kosong dan nama dengan titik/spasi di akhir.
        while (result.endsWith(".") || result.endsWith(" ")) {
            result = result.substring(0, result.length() - 1);
        }
        if (result.length() > 96) {
            result = result.substring(0, 96);
        }
        return result.length() == 0 ? "game" : result;
    }
}
