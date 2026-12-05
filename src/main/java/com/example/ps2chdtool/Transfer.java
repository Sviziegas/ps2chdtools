package com.example.ps2chdtool;

/** Format progres transfer: persen, MiB, kecepatan, dan estimasi sisa waktu. */
public final class Transfer {

    private static final long MIN_INTERVAL = 4L * 1024L * 1024L;

    private Transfer() {
    }

    /**
     * Jarak log progres berikutnya. File kecil tetap dapat beberapa update;
     * file besar tidak membanjiri log.
     */
    public static long interval(long total) {
        if (total <= 0) {
            return 16L * 1024L * 1024L;
        }
        long step = total / 100L;
        if (step < MIN_INTERVAL) {
            step = MIN_INTERVAL;
        }
        if (step > 64L * 1024L * 1024L) {
            step = 64L * 1024L * 1024L;
        }
        return step;
    }

    /** Baris log dengan prefix, mis. "Copy ISO: 45% (450/1000 MiB) · 12.3 MiB/s". */
    public static String report(String prefix, long copied, long total, long startedMillis) {
        return prefix + progress(copied, total, startedMillis);
    }

    public static String progress(long copied, long total, long startedMillis) {
        long elapsedMs = Math.max(1, System.currentTimeMillis() - startedMillis);
        long speed = copied * 1000L / elapsedMs;
        StringBuilder sb = new StringBuilder();
        if (total > 0) {
            sb.append(copied * 100 / total).append("% (")
                    .append(copied / (1024L * 1024L)).append("/")
                    .append(total / (1024L * 1024L)).append(" MiB)");
        } else {
            sb.append(copied / (1024L * 1024L)).append(" MiB");
        }
        if (speed > 0) {
            sb.append(" · ").append(String.format(java.util.Locale.US, "%.1f",
                    speed / (1024.0 * 1024.0))).append(" MiB/s");
            if (total > copied) {
                long eta = (total - copied) / speed;
                sb.append(" · sisa ").append(formatDuration(eta));
            }
        }
        return sb.toString();
    }

    private static String formatDuration(long seconds) {
        if (seconds < 60) {
            return seconds + " dtk";
        }
        long minutes = seconds / 60;
        long rest = seconds % 60;
        if (minutes < 60) {
            return minutes + " mnt " + rest + " dtk";
        }
        long hours = minutes / 60;
        return hours + " jam " + (minutes % 60) + " mnt";
    }
}
