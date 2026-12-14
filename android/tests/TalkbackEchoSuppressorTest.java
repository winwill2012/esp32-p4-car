package io.welinklab.p4car;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/** Standalone JVM/Android test. No microphone, network, media files or test libraries needed. */
public final class TalkbackEchoSuppressorTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        for (int rate : new int[]{16000, 44100, 48000}) verify(rate);
    }

    private static void verify(int rate) {
        int n = rate / 100;
        TalkbackEchoSuppressor filter = new TalkbackEchoSuppressor();
        ByteBuffer b = ByteBuffer.allocateDirect(n * 2).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer view = b.duplicate().order(ByteOrder.BIG_ENDIAN);
        view.position(4);
        Random rng = new Random(34);
        short[] speech = new short[45 * n];
        double x = 0;
        for (int i = 0; i < speech.length; i++) {
            x = .83 * x + 4000 * (rng.nextDouble() - .5);
            speech[i] = (short) (x * (1 + .65 * Math.sin(31.0 * i / rate)));
        }
        double input = 0, output = 0;
        for (int f = 0; f < 90; f++) {
            for (int i = 0; i < n; i++) {
                int v = speech[(f % 45) * n + i];
                if (f >= 45) v = -v / 2 + rng.nextInt(51) - 25;
                b.putShort(i * 2, (short) v);
                if (f >= 45) input += v * (double) v;
            }
            filter.process(view, rate, n * 2);
            check(view.position() == 4 && view.order() == ByteOrder.BIG_ENDIAN, "JNI buffer changed");
            for (int i = 0; i < n; i++) {
                int v = b.getShort(i * 2);
                if (f < 45) check(v == speech[f * n + i], "clean audio attenuated");
                else output += v * (double) v;
            }
        }
        check(output < 0.25 * input, "delayed feedback not suppressed");
        filter.reset();
        for (int f = 0; f < 15; f++) {
            for (int i = 0; i < n; i++) b.putShort(i * 2, (short) (9000 * Math.sin(2 * Math.PI * 2700 * i / rate)));
            filter.process(b, rate, n * 2);
        }
        for (int i = 0; i < n; i++) check(Math.abs(b.getShort(i * 2)) < 200, "sustained tone");
        filter.reset();
        for (int i = 0; i < n; i++) b.putShort(i * 2, speech[i]);
        filter.process(b, rate, n * 2);
        for (int i = 0; i < n; i++) check(b.getShort(i * 2) == speech[i], "previous session leaked");

        long[] times = new long[450];
        for (int f = 0; f < times.length; f++) {
            for (int i = 0; i < n; i++) b.putShort(i * 2, (short) rng.nextInt());
            long start = System.nanoTime();
            filter.process(b, rate, n * 2);
            times[f] = System.nanoTime() - start;
        }
        Arrays.sort(times);
        System.out.println("PASS " + rate + " Hz, noisy capture p99 us = " + times[times.length * 99 / 100] / 1000);
    }
}
