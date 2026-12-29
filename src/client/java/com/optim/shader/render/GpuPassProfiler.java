package com.optim.shader.render;

import org.lwjgl.opengl.ARBTimerQuery;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLCapabilities;

import java.util.Arrays;
import java.util.Locale;

public final class GpuPassProfiler {
    public enum Pass {
        SHADOW_GTAO("Shadow/GTAO"),
        CLOUDS_P0("CloudsP0"),
        SKY_P1("SkyP1"),
        GI("GI"),
        POINT_LIGHT("PtLight"),
        RADIANCE_COMP("RadComp"),
        WATER("Water"),
        POST_GODRAYS("Godrays"),
        POST_BLOOM("Bloom"),
        POST_HALO("Halo"),
        POST_COMP("PostComp"),
        BLITS("Blits");

        public final String label;
        Pass(String label) { this.label = label; }
    }

    private static final int RING_SIZE = 3;
    private static final int MAX_SPANS = 32;
    private static final int PASS_COUNT = Pass.values().length;

    public static boolean enabled = false;

    private static boolean initialized = false;
    private static boolean supported = false;
    private static boolean useCore33 = false;
    private static boolean inQuery = false;

    private static final int[][] startQueryIds = new int[RING_SIZE][MAX_SPANS];
    private static final int[][] endQueryIds   = new int[RING_SIZE][MAX_SPANS];
    private static final int[][] spanPass      = new int[RING_SIZE][MAX_SPANS];
    private static final int[] spanCount       = new int[RING_SIZE];
    private static final boolean[] slotUsed    = new boolean[RING_SIZE];
    private static int writeSlot = 0;

    private static final long[] framePassNs = new long[PASS_COUNT];
    private static final double[] emaMs     = new double[PASS_COUNT];
    private static final double[] peakMs    = new double[PASS_COUNT];
    private static double totalEmaMs  = 0.0;
    private static double totalPeakMs = 0.0;

    private static long lastPrintNanos = 0L;
    private static int framesInWindow  = 0;
    private static String lastSummary  = "";

    private GpuPassProfiler() {}

    private static void ensureInit() {
        if (initialized) return;
        initialized = true;
        try {
            GLCapabilities caps = GL.getCapabilities();
            useCore33 = (caps != null && caps.OpenGL33);
            supported = (caps != null && (useCore33 || caps.GL_ARB_timer_query));
            if (supported) {
                for (int r = 0; r < RING_SIZE; r++) {
                    GL15.glGenQueries(startQueryIds[r]);
                    GL15.glGenQueries(endQueryIds[r]);
                    spanCount[r] = 0;
                    slotUsed[r] = false;
                }
            }
        } catch (Throwable t) {
            supported = false;
        }
    }

    private static void queryTimestamp(int id) {
        if (useCore33) GL33.glQueryCounter(id, GL33.GL_TIMESTAMP);
        else ARBTimerQuery.glQueryCounter(id, ARBTimerQuery.GL_TIMESTAMP);
    }

    private static long getQueryResult64(int id) {
        return useCore33
            ? GL33.glGetQueryObjectui64(id, GL15.GL_QUERY_RESULT)
            : ARBTimerQuery.glGetQueryObjectui64(id, GL15.GL_QUERY_RESULT);
    }

    public static void begin(Pass pass) {
        if (!enabled) return;
        ensureInit();
        if (!supported || inQuery) return;
        int idx = spanCount[writeSlot];
        if (idx >= MAX_SPANS) return;
        spanPass[writeSlot][idx] = pass.ordinal();
        queryTimestamp(startQueryIds[writeSlot][idx]);
        inQuery = true;
    }

    public static void end() {
        if (!inQuery) return;
        int idx = spanCount[writeSlot];
        queryTimestamp(endQueryIds[writeSlot][idx]);
        inQuery = false;
        spanCount[writeSlot]++;
    }

    public static void endFrame() {
        if (!enabled) return;
        ensureInit();
        if (!supported) return;
        if (inQuery) end();

        slotUsed[writeSlot] = (spanCount[writeSlot] > 0);
        int readSlot = (writeSlot + 1) % RING_SIZE;

        if (slotUsed[readSlot]) {
            Arrays.fill(framePassNs, 0L);
            int n = spanCount[readSlot];
            long totalNs = 0L;
            boolean anyReady = false;
            for (int i = 0; i < n; i++) {
                int qStart = startQueryIds[readSlot][i];
                int qEnd   = endQueryIds[readSlot][i];
                if (GL15.glGetQueryObjecti(qEnd, GL15.GL_QUERY_RESULT_AVAILABLE) != 0
                        && GL15.glGetQueryObjecti(qStart, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                    long t0 = getQueryResult64(qStart);
                    long t1 = getQueryResult64(qEnd);
                    long ns = t1 - t0;
                    if (ns >= 0L && ns < 500_000_000L) {
                        framePassNs[spanPass[readSlot][i]] += ns;
                        totalNs += ns;
                        anyReady = true;
                    }
                }
            }
            if (anyReady) {
                double alpha = 0.08;
                for (int p = 0; p < PASS_COUNT; p++) {
                    double ms = framePassNs[p] * 1e-6;
                    emaMs[p] = (emaMs[p] == 0.0) ? ms : (emaMs[p] + (ms - emaMs[p]) * alpha);
                    if (ms > peakMs[p]) peakMs[p] = ms;
                }
                double totMs = totalNs * 1e-6;
                totalEmaMs = (totalEmaMs == 0.0) ? totMs : (totalEmaMs + (totMs - totalEmaMs) * alpha);
                if (totMs > totalPeakMs) totalPeakMs = totMs;
            }
        }

        writeSlot = readSlot;
        spanCount[writeSlot] = 0;
        slotUsed[writeSlot] = false;

        framesInWindow++;
        long now = System.nanoTime();
        if (lastPrintNanos == 0L) {
            lastPrintNanos = now;
        } else if (now - lastPrintNanos >= 2_000_000_000L) {
            double sec = (now - lastPrintNanos) * 1e-9;
            double fps = framesInWindow / Math.max(sec, 0.001);
            StringBuilder sb = new StringBuilder(256);
            sb.append(String.format(Locale.ROOT,
                "[OptimProfiler] %.1f FPS | ShaderGPU: %.2fms (peak %.2fms)",
                fps, totalEmaMs, totalPeakMs));
            Pass[] passes = Pass.values();
            for (int p = 0; p < PASS_COUNT; p++) {
                if (emaMs[p] >= 0.01 || peakMs[p] >= 0.05) {
                    sb.append(String.format(Locale.ROOT, " | %s: %.2f(%.1f)",
                        passes[p].label, emaMs[p], peakMs[p]));
                }
                peakMs[p] = 0.0;
            }
            totalPeakMs = 0.0;
            framesInWindow = 0;
            lastPrintNanos = now;
            lastSummary = sb.toString();
            System.out.println(lastSummary);
        }
    }

    public static String getLastSummary() {
        return lastSummary;
    }

    public static void destroy() {
        if (!initialized) return;
        inQuery = false;
        if (supported) {
            for (int r = 0; r < RING_SIZE; r++) {
                GL15.glDeleteQueries(startQueryIds[r]);
                GL15.glDeleteQueries(endQueryIds[r]);
                Arrays.fill(startQueryIds[r], 0);
                Arrays.fill(endQueryIds[r], 0);
                spanCount[r] = 0;
                slotUsed[r] = false;
            }
        }
        initialized = false;
        supported = false;
        Arrays.fill(emaMs, 0.0);
        Arrays.fill(peakMs, 0.0);
        totalEmaMs = 0.0;
        totalPeakMs = 0.0;
        lastPrintNanos = 0L;
        framesInWindow = 0;
    }
}