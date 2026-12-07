package com.example.ps2chdtool;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Util copy stream dengan buffer, progres, dan pembatalan yang konsisten. */
public final class StreamCopy {

    public interface Logger {
        void log(String message);
    }

    public interface Cancel {
        boolean isCancelled();
    }

    public static final class Result {
        public final long copied;
        public final long elapsedMs;

        public Result(long copied, long elapsedMs) {
            this.copied = copied;
            this.elapsedMs = elapsedMs;
        }
    }

    private StreamCopy() {
    }

    public static Result copy(InputStream in, OutputStream out, byte[] buffer,
                              long total, String progressLabel,
                              Logger logger, Cancel cancel, String cancelMessage)
            throws IOException {
        if (buffer == null || buffer.length == 0) {
            buffer = new byte[1024 * 1024];
        }
        long copied = 0;
        long started = System.currentTimeMillis();
        long nextReport = (logger == null || progressLabel == null)
                ? Long.MAX_VALUE : Transfer.interval(total);
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (cancel != null && cancel.isCancelled()) {
                throw new ChdConverter.CancelledException(cancelMessage == null
                        ? "Operasi dibatalkan oleh user." : cancelMessage);
            }
            out.write(buffer, 0, n);
            copied += n;
            if (copied >= nextReport) {
                logger.log(Transfer.report(progressLabel, copied, total, started));
                nextReport = copied + Transfer.interval(total);
            }
        }
        out.flush();
        return new Result(copied, Math.max(1, System.currentTimeMillis() - started));
    }
}
