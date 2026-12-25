package com.optim.shader.render;

public final class CloudNoiseBaker {
    private CloudNoiseBaker() {}

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    private static float remap01(float val, float lo, float hi) {
        return clamp01((val - lo) / Math.max(hi - lo, 1e-4f));
    }

    private static int hash2PeriodicInt(int ix, int iy, int period, int seed) {
        int x = ((ix % period) + period) % period;
        int y = ((iy % period) + period) % period;
        int h = x * 374761393 + y * 668265263 + seed * 1442695041;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private static float[] buildPerlinGrad2D(int period, int seed) {
        float[] grads = new float[period * period * 2];
        int k = 0;
        for (int y = 0; y < period; y++) {
            for (int x = 0; x < period; x++) {
                int h = hash2PeriodicInt(x, y, period, seed);
                double ang = ((h & 0xffff) / 65536.0) * Math.PI * 2.0;
                grads[k++] = (float) Math.cos(ang);
                grads[k++] = (float) Math.sin(ang);
            }
        }
        return grads;
    }

    private static float perlinPeriodicTable(float u, float v, int period, int mask, float[] grads) {
        float x = u * period;
        float y = v * period;
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        float fx = x - ix;
        float fy = y - iy;
        float sx = fx * fx * fx * (fx * (fx * 6.0f - 15.0f) + 10.0f);
        float sy = fy * fy * fy * (fy * (fy * 6.0f - 15.0f) + 10.0f);

        int x0 = ix & mask, x1 = (ix + 1) & mask;
        int y0 = (iy & mask) * period, y1 = ((iy + 1) & mask) * period;

        int i = (y0 + x0) * 2; float n00 = grads[i] * fx + grads[i + 1] * fy;
        i = (y0 + x1) * 2;     float n10 = grads[i] * (fx - 1.0f) + grads[i + 1] * fy;
        i = (y1 + x0) * 2;     float n01 = grads[i] * fx + grads[i + 1] * (fy - 1.0f);
        i = (y1 + x1) * 2;     float n11 = grads[i] * (fx - 1.0f) + grads[i + 1] * (fy - 1.0f);

        float nx0 = n00 + (n10 - n00) * sx;
        float nx1 = n01 + (n11 - n01) * sx;
        return clamp01((nx0 + (nx1 - nx0) * sy) * 0.72f + 0.5f);
    }

    private static float worleyPeriodic(float u, float v, int period, int seed) {
        float x = u * period;
        float y = v * period;
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        float fx = x - ix;
        float fy = y - iy;
        float minD2 = 2.0f;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int h = hash2PeriodicInt(ix + dx, iy + dy, period, seed);
                float rx = (h & 0xffff) / 65536.0f;
                float ry = ((h >>> 16) & 0xffff) / 65536.0f;
                float px = dx + 0.12f + rx * 0.76f - fx;
                float py = dy + 0.12f + ry * 0.76f - fy;
                float d2 = px * px + py * py;
                if (d2 < minD2) minD2 = d2;
            }
        }
        return clamp01(1.0f - (float) Math.sqrt(minD2));
    }

    /** 2D Seamless Weather + Rain-Curtain + Breakup Atlas (256x256 RGBA). */
    public static byte[] generateCloudNoiseRGBA(int size) {
        float[] g2 = buildPerlinGrad2D(2, 71);
        float[] g4 = buildPerlinGrad2D(4, 89);
        float[] g8 = buildPerlinGrad2D(8, 107);
        float[] g16 = buildPerlinGrad2D(16, 131);
        byte[] data = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            float v = (float) y / size;
            for (int x = 0; x < size; x++) {
                float u = (float) x / size;
                float w4 = worleyPeriodic(u, v, 4, 11);
                float w8 = worleyPeriodic(u, v, 8, 23);
                float w16 = worleyPeriodic(u, v, 16, 37);
                float w28 = worleyPeriodic(u, v, 28, 53);

                float p2 = perlinPeriodicTable(u, v, 2, 1, g2);
                float p4 = perlinPeriodicTable(u, v, 4, 3, g4);
                float p8 = perlinPeriodicTable(u, v, 8, 7, g8);
                float p16 = perlinPeriodicTable(u, v, 16, 15, g16);

                float perlinBase = p4 * 0.56f + p8 * 0.29f + p16 * 0.15f;
                float worleyFbm = w4 * 0.625f + w8 * 0.25f + w16 * 0.125f;
                float pw = remap01(perlinBase, (1.0f - worleyFbm) * 0.72f, 1.0f);
                float rChan = clamp01(pw * 0.72f + worleyFbm * 0.28f);
                float gChan = clamp01(w8 * 0.55f + w16 * 0.30f + w28 * 0.15f);
                float bChan = remap01(w8 * 0.28f + w16 * 0.44f + w28 * 0.28f, 0.24f, 0.88f);
                float aChan = clamp01(p2 * 0.58f + p4 * 0.28f + p8 * 0.14f);

                int idx = (y * size + x) * 4;
                data[idx]     = (byte) Math.round(rChan * 255.0f);
                data[idx + 1] = (byte) Math.round(gChan * 255.0f);
                data[idx + 2] = (byte) Math.round(bChan * 255.0f);
                data[idx + 3] = (byte) Math.round(aChan * 255.0f);
            }
        }
        return data;
    }

    private static long hash3UInt(int x, int y, int z, int seed) {
        int h = x * 374761393 + y * 668265263 + z * 2147483647 + seed * 1442695041;
        h = (h ^ (h >>> 13)) * 1274126177;
        return (h ^ (h >>> 16)) & 0xffffffffL;
    }

    private static float[] buildWorleyGrid3D(int period, int seed) {
        float[] pts = new float[period * period * period * 3];
        int k = 0;
        for (int z = 0; z < period; z++) {
            for (int y = 0; y < period; y++) {
                for (int x = 0; x < period; x++) {
                    pts[k++] = 0.10f + (float) (hash3UInt(x, y, z, seed) / 4294967296.0) * 0.80f;
                    pts[k++] = 0.10f + (float) (hash3UInt(x, y, z, seed + 97) / 4294967296.0) * 0.80f;
                    pts[k++] = 0.10f + (float) (hash3UInt(x, y, z, seed + 193) / 4294967296.0) * 0.80f;
                }
            }
        }
        return pts;
    }

    private static void fillWorleyVolume3D(float[] out, int size, int period, int seed) {
        float[] pts = buildWorleyGrid3D(period, seed);
        int mask = period - 1;
        int p2 = period * period;
        float invSize = (float) period / size;
        int[] zSlices = new int[3];
        int[] yRows = new int[3];

        int idx = 0;
        for (int z = 0; z < size; z++) {
            float gz = z * invSize;
            int iz = (int) gz;
            float fz = gz - iz;
            zSlices[0] = ((iz - 1) & mask) * p2;
            zSlices[1] = (iz & mask) * p2;
            zSlices[2] = ((iz + 1) & mask) * p2;

            for (int y = 0; y < size; y++) {
                float gy = y * invSize;
                int iy = (int) gy;
                float fy = gy - iy;
                yRows[0] = ((iy - 1) & mask) * period;
                yRows[1] = (iy & mask) * period;
                yRows[2] = ((iy + 1) & mask) * period;

                for (int x = 0; x < size; x++) {
                    float gx = x * invSize;
                    int ix = (int) gx;
                    float fx = gx - ix;
                    int xm1 = (ix - 1) & mask;
                    int x0 = ix & mask;
                    int xp1 = (ix + 1) & mask;

                    float minD2 = 3.0f;
                    for (int dz = -1; dz <= 1; dz++) {
                        int zOff = zSlices[dz + 1];
                        float dzBase = dz - fz;
                        for (int dy = -1; dy <= 1; dy++) {
                            int zyOff = zOff + yRows[dy + 1];
                            float dyBase = dy - fy;

                            int c = (zyOff + xm1) * 3;
                            float dx = -1.0f - fx + pts[c], ddy = dyBase + pts[c + 1], ddz = dzBase + pts[c + 2];
                            float d2 = dx * dx + ddy * ddy + ddz * ddz;
                            if (d2 < minD2) minD2 = d2;

                            c = (zyOff + x0) * 3;
                            dx = -fx + pts[c]; ddy = dyBase + pts[c + 1]; ddz = dzBase + pts[c + 2];
                            d2 = dx * dx + ddy * ddy + ddz * ddz;
                            if (d2 < minD2) minD2 = d2;

                            c = (zyOff + xp1) * 3;
                            dx = 1.0f - fx + pts[c]; ddy = dyBase + pts[c + 1]; ddz = dzBase + pts[c + 2];
                            d2 = dx * dx + ddy * ddy + ddz * ddz;
                            if (d2 < minD2) minD2 = d2;
                        }
                    }
                    // C1-smooth inverted smoothstep dome: broad plump top & crease-free valley (zero pixel grit)
                    float r = Math.min(1.0f, (float) Math.sqrt(minD2) * 1.02f);
                    out[idx++] = 1.0f - r * r * (3.0f - 2.0f * r);
                }
            }
        }

        float lo = 1e9f, hi = -1e9f;
        for (float v : out) {
            if (v < lo) lo = v;
            if (v > hi) hi = v;
        }
        float invSpan = 1.0f / Math.max(hi - lo, 1e-4f);
        for (int i = 0; i < out.length; i++) {
            out[i] = (out[i] - lo) * invSpan;
        }
    }

    /** Single-Channel R8 3D Detail Erosion Volume (64^3 = 256 KB). */
    public static byte[] generateCloudDetail3DR8(int size) {
        int n = size * size * size;
        float[] w4 = new float[n];
        float[] w8 = new float[n];

        fillWorleyVolume3D(w4, size, 4, 211);
        fillWorleyVolume3D(w8, size, 8, 251);

        byte[] data = new byte[n];
        for (int i = 0; i < n; i++) {
            float fbm = w4[i] * 0.72f + w8[i] * 0.28f;
            data[i] = (byte) Math.round(fbm * 255.0f);
        }
        return data;
    }

    private static float sampleChannelBilinear(byte[] rgba, int size, int mask, int ch, float fx, float fy) {
        int x0 = ((int) Math.floor(fx)) & mask;
        int y0 = ((int) Math.floor(fy)) & mask;
        int x1 = (x0 + 1) & mask;
        int y1 = (y0 + 1) & mask;
        float tx = fx - (float) Math.floor(fx);
        float ty = fy - (float) Math.floor(fy);
        float v00 = (rgba[(y0 * size + x0) * 4 + ch] & 0xFF) * (1.0f / 255.0f);
        float v10 = (rgba[(y0 * size + x1) * 4 + ch] & 0xFF) * (1.0f / 255.0f);
        float v01 = (rgba[(y1 * size + x0) * 4 + ch] & 0xFF) * (1.0f / 255.0f);
        float v11 = (rgba[(y1 * size + x1) * 4 + ch] & 0xFF) * (1.0f / 255.0f);
        float vx0 = v00 + (v10 - v00) * tx;
        float vx1 = v01 + (v11 - v01) * tx;
        return vx0 + (vx1 - vx0) * ty;
    }

    /** Pre-bakes exact 0.012-UV finite differences of weather G & B channels into RGBA16F (6 fetches -> 2). */
    public static float[] generateWaterDerivRGBA(int size, byte[] weatherRGBA) {
        int mask = size - 1;
        float[] p4a  = buildPerlinGrad2D(4, 307);
        float[] p8a  = buildPerlinGrad2D(8, 353);
        float[] p16a = buildPerlinGrad2D(16, 401);
        float[] p32a = buildPerlinGrad2D(32, 449);
        float[] p8b  = buildPerlinGrad2D(8, 503);
        float[] p16b = buildPerlinGrad2D(16, 557);
        float[] p32b = buildPerlinGrad2D(32, 607);
        float[] p64b = buildPerlinGrad2D(64, 659);
        float[] h0 = new float[size * size];
        float[] h1 = new float[size * size];
        float invSize = 1.0f / size;
        for (int y = 0; y < size; y++) {
            float v = y * invSize;
            int row = y * size;
            for (int x = 0; x < size; x++) {
                float u = x * invSize;
                h0[row + x] = perlinPeriodicTable(u, v, 4, 3, p4a) * 0.34f
                            + perlinPeriodicTable(u, v, 8, 7, p8a) * 0.30f
                            + perlinPeriodicTable(u, v, 16, 15, p16a) * 0.22f
                            + perlinPeriodicTable(u, v, 32, 31, p32a) * 0.14f;
                h1[row + x] = perlinPeriodicTable(u, v, 8, 7, p8b) * 0.30f
                            + perlinPeriodicTable(u, v, 16, 15, p16b) * 0.30f
                            + perlinPeriodicTable(u, v, 32, 31, p32b) * 0.24f
                            + perlinPeriodicTable(u, v, 64, 63, p64b) * 0.16f;
            }
        }
        float[] out = new float[size * size * 4];
        int k = 0;
        for (int y = 0; y < size; y++) {
            int ym = ((y - 1) & mask) * size;
            int y0 = y * size;
            int yp = ((y + 1) & mask) * size;
            for (int x = 0; x < size; x++) {
                int xm = (x - 1) & mask;
                int xp = (x + 1) & mask;
                out[k++] = (h0[y0 + xp] - h0[y0 + xm]) * 1.35f;
                out[k++] = (h0[yp + x]  - h0[ym + x])  * 1.35f;
                out[k++] = (h1[y0 + xp] - h1[y0 + xm]) * 1.35f;
                out[k++] = (h1[yp + x]  - h1[ym + x])  * 1.35f;
            }
        }
        return out;
    }
}