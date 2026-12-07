package com.example.ps2chdtool;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Penulis log non-blocking.
 *
 * Baris log masuk ke queue dan ditulis oleh satu thread background memakai
 * BufferedWriter. Tidak ada flush per baris dan tidak ada I/O disk di main
 * thread. File dirotasi ke "*.1" supaya riwayat lama tidak langsung hilang.
 */
final class LogStore {

    private static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;
    private static final int MAX_RECENT_LINES = 2000;
    private static final long FLUSH_INTERVAL_MS = 1500L;
    private static final int FLUSH_BYTES = 64 * 1024;
    private static final long ROTATE_CHECK_MS = 5000L;

    private final File file;
    private final Object writeLock = new Object();
    private final Object recentLock = new Object();
    private final ArrayDeque<String> recent = new ArrayDeque<String>();
    private final ExecutorService writer;
    private volatile boolean closed;

    private BufferedWriter out;
    private long pendingBytes;
    private long lastFlush;
    private long lastRotateCheck;

    LogStore(File file) {
        this.file = file;
        this.writer = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "log-writer");
                t.setDaemon(true);
                return t;
            }
        });
    }

    void append(String line) {
        if (line == null || closed) {
            return;
        }
        synchronized (recentLock) {
            recent.addLast(line);
            while (recent.size() > MAX_RECENT_LINES) {
                recent.removeFirst();
            }
        }
        final String text = line + "\n";
        try {
            writer.execute(new Runnable() {
                @Override
                public void run() {
                    write(text);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Aplikasi sedang ditutup.
        }
    }

    List<String> snapshot() {
        synchronized (recentLock) {
            return new ArrayList<String>(recent);
        }
    }

    void clear() {
        synchronized (recentLock) {
            recent.clear();
        }
        try {
            writer.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (writeLock) {
                        closeStreamLocked();
                        try {
                            if (file.exists()) {
                                file.delete();
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** Paksa semua baris yang tertunda ditulis dan di-flush (mis. sebelum crash). */
    void flushNow() {
        if (closed) {
            return;
        }
        if ("log-writer".equals(Thread.currentThread().getName())) {
            flushInternal();
            return;
        }
        try {
            Future<?> future = writer.submit(new Runnable() {
                @Override
                public void run() {
                    flushInternal();
                }
            });
            future.get(3, TimeUnit.SECONDS);
        } catch (Throwable ignored) {
            flushInternal();
        }
    }

    void close() {
        if (closed) {
            return;
        }
        flushNow();
        synchronized (writeLock) {
            closed = true;
            closeStreamLocked();
        }
        writer.shutdown();
        try {
            writer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void write(String text) {
        synchronized (writeLock) {
            if (closed) {
                return;
            }
            try {
                if (out == null) {
                    out = new BufferedWriter(new OutputStreamWriter(
                            new FileOutputStream(file, true), "UTF-8"), 64 * 1024);
                    lastFlush = System.currentTimeMillis();
                    lastRotateCheck = lastFlush;
                }
                out.write(text);
                pendingBytes += text.length();
                updateFileLocked();
            } catch (Throwable t) {
                closeStreamLocked();
            }
        }
    }

    private void updateFileLocked() {
        long now = System.currentTimeMillis();
        try {
            if (pendingBytes >= FLUSH_BYTES || now - lastFlush >= FLUSH_INTERVAL_MS) {
                if (out != null) {
                    out.flush();
                }
                pendingBytes = 0;
                lastFlush = now;
            }
            if (now - lastRotateCheck >= ROTATE_CHECK_MS) {
                lastRotateCheck = now;
                if (out != null && file.length() > MAX_FILE_BYTES) {
                    rotateLocked();
                }
            }
        } catch (IOException ignored) {
            closeStreamLocked();
        }
    }

    private void rotateLocked() {
        closeStreamLocked();
        File old = new File(file.getPath() + ".1");
        try {
            if (old.exists()) {
                old.delete();
            }
            if (!file.renameTo(old)) {
                file.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private void flushInternal() {
        synchronized (writeLock) {
            if (out == null) {
                return;
            }
            try {
                out.flush();
                pendingBytes = 0;
                lastFlush = System.currentTimeMillis();
            } catch (IOException ignored) {
                closeStreamLocked();
            }
        }
    }

    private void closeStreamLocked() {
        if (out != null) {
            try {
                out.flush();
            } catch (Throwable ignored) {
            }
            try {
                out.close();
            } catch (Throwable ignored) {
            }
            out = null;
        }
        pendingBytes = 0;
    }
}
