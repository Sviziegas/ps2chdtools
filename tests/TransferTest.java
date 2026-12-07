package com.example.ps2chdtool;

public final class TransferTest {

    private static final long MIB = 1024L * 1024L;

    public static void main(String[] args) {
        expect(Transfer.interval(0), 16 * MIB);
        expect(Transfer.interval(100 * MIB), 4 * MIB);
        expect(Transfer.interval(1000 * MIB), 10 * MIB);
        expect(Transfer.interval(100000 * MIB), 64 * MIB);

        String zero = Transfer.progress(0, 100 * MIB, System.currentTimeMillis());
        if (!zero.equals("0% (0/100 MiB)")) {
            throw new AssertionError("progres nol: " + zero);
        }

        String half = Transfer.progress(50 * MIB, 100 * MIB, System.currentTimeMillis());
        if (!half.startsWith("50% (50/100 MiB)") || !half.contains("MiB/s")) {
            throw new AssertionError("progres separuh: " + half);
        }

        String unknown = Transfer.progress(5 * MIB, 0, System.currentTimeMillis());
        if (!unknown.startsWith("5 MiB")) {
            throw new AssertionError("progres total tak diketahui: " + unknown);
        }
        System.out.println("TransferTest OK");
    }

    private static void expect(long actual, long expected) {
        if (actual != expected) {
            throw new AssertionError("diharapkan " + expected + ", dapat " + actual);
        }
    }
}
