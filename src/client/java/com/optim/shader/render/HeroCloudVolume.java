package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Streams a 128^3 VDB volume straight into off-heap memory on a background thread
 * and builds a conservative 32^3 RGBA8 3D Chebyshev SDF for lossless empty-space leaping.
 */
public class HeroCloudVolume {
    public static final int DIM = 128;
    private static final int SDF_DIM = 32;
    private static final int SDF_N = SDF_DIM * SDF_DIM * SDF_DIM;

    private final String resourcePath;
    private final int channels;
    private final boolean repeatXZ;
    private final boolean buildSdf;
    private int textureId = 0;
    private int sdfTexId = 0;
    private volatile ByteBuffer preBuf = null;
    private volatile ByteBuffer preSdfBuf = null;

    public HeroCloudVolume(String resourcePath) { this(resourcePath, 1, false); }
    public HeroCloudVolume(String resourcePath, int channels) { this(resourcePath, channels, false); }
    public HeroCloudVolume(String resourcePath, int channels, boolean repeatXZ) {
        this.resourcePath = resourcePath;
        this.channels = (channels == 4) ? 4 : 1;
        this.repeatXZ = repeatXZ;
        this.buildSdf = (!repeatXZ && this.channels == 4);
    }

    private ByteBuffer loadDirectBuffer() throws IOException {
        int expectedBytes = DIM * DIM * DIM * channels;
        try (InputStream in = HeroCloudVolume.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new RuntimeException("Missing baked cloud volume: " + resourcePath);
            }
            ByteBuffer buf = MemoryUtil.memAlloc(expectedBytes);
            try {
                byte[] chunk = new byte[65536];
                int total = 0;
                int n;
                while ((n = in.read(chunk)) > 0) {
                    if (total + n > expectedBytes) {
                        throw new RuntimeException("Volume too large for " + resourcePath);
                    }
                    buf.put(chunk, 0, n);
                    total += n;
                }
                if (total != expectedBytes) {
                    throw new RuntimeException("Invalid volume size for " + resourcePath + ": got " + total + ", expected " + expectedBytes);
                }
                buf.flip();
                return buf;
            } catch (Throwable t) {
                MemoryUtil.memFree(buf);
                throw t;
            }
        }
    }

    /**
     * Exact 2-pass 3D Chebyshev (L_inf) distance transform on 32^3 per RGBA channel.
     * Marks any coarse cell within 1 fine voxel of non-zero density as occupied (exact for GL_LINEAR bleed).
     */
    private static ByteBuffer buildChebyshevSdf32(ByteBuffer volBuf) {
        int[] dist = new int[4 * SDF_N];
        Arrays.fill(dist, SDF_DIM);

        int off = 0;
        for (int z = 0; z < DIM; z++) {
            int bz0 = (z > 0 ? z - 1 : 0) >> 2;
            int bz1 = (z < DIM - 1 ? z + 1 : DIM - 1) >> 2;
            for (int y = 0; y < DIM; y++) {
                int by0 = (y > 0 ? y - 1 : 0) >> 2;
                int by1 = (y < DIM - 1 ? y + 1 : DIM - 1) >> 2;
                for (int x = 0; x < DIM; x++) {
                    byte r = volBuf.get(off);
                    byte g = volBuf.get(off + 1);
                    byte b = volBuf.get(off + 2);
                    byte a = volBuf.get(off + 3);
                    off += 4;
                    if ((r | g | b | a) == 0) continue;

                    int bx0 = (x > 0 ? x - 1 : 0) >> 2;
                    int bx1 = (x < DIM - 1 ? x + 1 : DIM - 1) >> 2;
                    for (int bz = bz0; bz <= bz1; bz++) {
                        int zBase = bz << 10;
                        for (int by = by0; by <= by1; by++) {
                            int zyBase = zBase | (by << 5);
                            for (int bx = bx0; bx <= bx1; bx++) {
                                int cell = zyBase | bx;
                                if (r != 0) dist[cell] = 0;
                                if (g != 0) dist[SDF_N + cell] = 0;
                                if (b != 0) dist[2 * SDF_N + cell] = 0;
                                if (a != 0) dist[3 * SDF_N + cell] = 0;
                            }
                        }
                    }
                }
            }
        }

        // Exact 2-pass 26-connected Chebyshev relaxation (forward 13 neighbors + backward 13 neighbors)
        for (int c = 0; c < 4; c++) {
            int base = c * SDF_N;
            for (int z = 0; z < SDF_DIM; z++) {
                for (int y = 0; y < SDF_DIM; y++) {
                    for (int x = 0; x < SDF_DIM; x++) {
                        int idx = base + ((z << 10) | (y << 5) | x);
                        int best = dist[idx];
                        if (best == 0) continue;
                        for (int dz = -1; dz <= 0; dz++) {
                            int nz = z + dz;
                            if (nz < 0) continue;
                            for (int dy = -1; dy <= 1; dy++) {
                                if (dz == 0 && dy > 0) break;
                                int ny = y + dy;
                                if (ny < 0 || ny >= SDF_DIM) continue;
                                for (int dx = -1; dx <= 1; dx++) {
                                    if (dz == 0 && dy == 0 && dx >= 0) break;
                                    int nx = x + dx;
                                    if (nx < 0 || nx >= SDF_DIM) continue;
                                    int cand = dist[base + ((nz << 10) | (ny << 5) | nx)] + 1;
                                    if (cand < best) best = cand;
                                }
                            }
                        }
                        dist[idx] = best;
                    }
                }
            }

            for (int z = SDF_DIM - 1; z >= 0; z--) {
                for (int y = SDF_DIM - 1; y >= 0; y--) {
                    for (int x = SDF_DIM - 1; x >= 0; x--) {
                        int idx = base + ((z << 10) | (y << 5) | x);
                        int best = dist[idx];
                        if (best == 0) continue;
                        for (int dz = 0; dz <= 1; dz++) {
                            int nz = z + dz;
                            if (nz >= SDF_DIM) continue;
                            for (int dy = -1; dy <= 1; dy++) {
                                if (dz == 0 && dy < 0) continue;
                                int ny = y + dy;
                                if (ny < 0 || ny >= SDF_DIM) continue;
                                for (int dx = -1; dx <= 1; dx++) {
                                    if (dz == 0 && dy == 0 && dx <= 0) continue;
                                    int nx = x + dx;
                                    if (nx < 0 || nx >= SDF_DIM) continue;
                                    int cand = dist[base + ((nz << 10) | (ny << 5) | nx)] + 1;
                                    if (cand < best) best = cand;
                                }
                            }
                        }
                        dist[idx] = best;
                    }
                }
            }
        }

        ByteBuffer sdfBuf = MemoryUtil.memAlloc(SDF_N * 4);
        for (int i = 0; i < SDF_N; i++) {
            sdfBuf.put((byte) Math.min(31, dist[i]));
            sdfBuf.put((byte) Math.min(31, dist[SDF_N + i]));
            sdfBuf.put((byte) Math.min(31, dist[2 * SDF_N + i]));
            sdfBuf.put((byte) Math.min(31, dist[3 * SDF_N + i]));
        }
        sdfBuf.flip();
        return sdfBuf;
    }

    public void preloadCpu() {
        if (textureId != 0 || preBuf != null) return;
        try {
            ByteBuffer buf = loadDirectBuffer();
            if (buildSdf) {
                preSdfBuf = buildChebyshevSdf32(buf);
            }
            preBuf = buf;
        } catch (Throwable ignored) {}
    }

    public void ensureInit() {
        if (textureId != 0) return;

        ByteBuffer buf = preBuf;
        ByteBuffer sdfBuf = preSdfBuf;
        preBuf = null;
        preSdfBuf = null;
        if (buf == null) {
            try {
                buf = loadDirectBuffer();
                if (buildSdf) sdfBuf = buildChebyshevSdf32(buf);
            } catch (IOException e) {
                throw new RuntimeException("Failed to read cloud volume: " + resourcePath, e);
            }
        }

        int internalFormat = (channels == 4) ? GL11.GL_RGBA8 : GL30.GL_R8;
        int pixelFormat = (channels == 4) ? GL11.GL_RGBA : GL11.GL_RED;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex3D = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        try {
            textureId = GL11.glGenTextures();
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, textureId);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                GL12.glTexImage3D(
                    GL12.GL_TEXTURE_3D, 0, internalFormat,
                    DIM, DIM, DIM, 0,
                    pixelFormat, GL11.GL_UNSIGNED_BYTE, buf
                );
            }

            int wrapXZ = repeatXZ ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE;
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, wrapXZ);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, wrapXZ);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);

            if (sdfBuf != null) {
                sdfTexId = GL11.glGenTextures();
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, sdfTexId);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                    GL12.glTexImage3D(
                        GL12.GL_TEXTURE_3D, 0, GL11.GL_RGBA8,
                        SDF_DIM, SDF_DIM, SDF_DIM, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, sdfBuf
                    );
                }
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);
            }
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, prevTex3D);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            MemoryUtil.memFree(buf);
            if (sdfBuf != null) MemoryUtil.memFree(sdfBuf);
        }
    }

    public void bind(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, textureId);
    }

    public void bindSdf(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, sdfTexId);
    }

    public void destroy() {
        if (textureId != 0) { GL11.glDeleteTextures(textureId); textureId = 0; }
        if (sdfTexId != 0)  { GL11.glDeleteTextures(sdfTexId);  sdfTexId = 0; }
        ByteBuffer b = preBuf; preBuf = null;
        if (b != null) MemoryUtil.memFree(b);
        ByteBuffer s = preSdfBuf; preSdfBuf = null;
        if (s != null) MemoryUtil.memFree(s);
    }
}