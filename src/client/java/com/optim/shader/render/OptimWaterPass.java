package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * Phase 2 Optim River Physical Optical Water Pass:
 * 1. Captures opaqueColor + opaqueDepth at AFTER_ENTITIES, then updates opaqueColor with post-GI/light frame
 * 2. Captures transDepth at AFTER_TRANSLUCENT (zero OpenGL depth feedback loop)
 * 3. Incremental 320x320 (+/-160m) 1-block water mask with -2000 unloaded sentinel, 250ms stream retry,
 *    and 500ms local 29x29 refresh for immediate bucket/block updates
 */
public class OptimWaterPass {
    private static final int WM_RES = 320; // +/-160 blocks at exact 1-block resolution
    private static final float WM_SPAN = (float) WM_RES;
    private static final float UNLOADED_SENTINEL = -2000.0f;
    private static final float DRY_SENTINEL = -1000.0f;
    private static final int LOCAL_REFRESH_RAD = 14; // 29x29 local sub-rect around camera

    private static final int MAX_LIVE_WAKES = 4;
    private static final int MAX_TRAIL_WAKES = 12;

    private SkyShaderProgram waterShader;

    private int opaqueFbo = 0;
    private int opaqueColorTex = 0;
    private int opaqueDepthTex = 0;
    private int transDepthFbo = 0;
    private int transDepthTex = 0;
    private int snapW = 0;
    private int snapH = 0;
    private int snapDepthFmt = 0;
    private int cachedSrcDepthTex = -1;
    private int cachedSrcDepthW = -1;
    private int cachedSrcDepthH = -1;
    private int cachedDepthFmt = GL14.GL_DEPTH_COMPONENT24;

    private int waterMapTex = 0;
    private FloatBuffer waterMapBuf = null;
    private FloatBuffer localWaterBuf = null;
    private final float[] wmCache = new float[WM_RES * WM_RES * 2];
    private final float[] wmScratch = new float[WM_RES * WM_RES * 2];
    private ClientWorld lastWmWorld = null;
    private float wmCenterX = Float.NaN;
    private float wmCenterZ = Float.NaN;
    private int wmStartX = Integer.MIN_VALUE;
    private int wmStartZ = Integer.MIN_VALUE;
    private boolean wmHadUnloaded = false;
    private long lastWmUpdateNanos = 0L;
    private long lastLocalRefreshNanos = 0L;
    private long lastFullRefreshNanos = 0L;
    private final BlockPos.Mutable mutablePos = new BlockPos.Mutable();

    private final Matrix4f invProj = new Matrix4f();
    private final Matrix4f invView = new Matrix4f();
    private final int[] viewport = new int[4];
    private final int[] savedTex2D = new int[3];

    private final float[] liveWakePos = new float[MAX_LIVE_WAKES * 4];
    private final float[] liveWakeDir = new float[MAX_LIVE_WAKES * 4];
    private int liveWakeCount = 0;

    private final float[] trailX = new float[MAX_TRAIL_WAKES];
    private final float[] trailZ = new float[MAX_TRAIL_WAKES];
    private final float[] trailAge = new float[MAX_TRAIL_WAKES];
    private final float[] trailStrength = new float[MAX_TRAIL_WAKES];
    private final float[] trailUniforms = new float[MAX_TRAIL_WAKES * 4];
    private int trailCursor = 0;
    private float trailEmitAccum = 0.0f;
    private long lastWakeNanos = 0L;

    private boolean opaqueCaptured = false;
    private boolean opaqueColorLit = false;

    public boolean isReadyToRender(SkySpectrumController spectrum, Camera camera) {
        return opaqueCaptured
            && spectrum.waterMode != 2
            && camera.getSubmersionType() != CameraSubmersionType.LAVA
            && camera.getSubmersionType() != CameraSubmersionType.POWDER_SNOW;
    }

    private void saveMcTextureUnits() {
        for (int u = 0; u < 3; u++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            savedTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }
    }

    private void restoreMcTextureUnits() {
        for (int u = 2; u >= 0; u--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedTex2D[u]);
        }
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
    }

    public void ensureInit() {
        if (waterShader != null) return;
        waterShader = new SkyShaderProgram(
            "/assets/optimshader/shaders/fullscreen_quad.vsh",
            "/assets/optimshader/shaders/optim_water.fsh"
        );

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        waterMapBuf = MemoryUtil.memAllocFloat(WM_RES * WM_RES * 2);
        int localSide = LOCAL_REFRESH_RAD * 2 + 1;
        localWaterBuf = MemoryUtil.memAllocFloat(localSide * localSide * 2);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            waterMapTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterMapTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RG16F, WM_RES, WM_RES, 0, GL30.GL_RG, GL11.GL_FLOAT, (ByteBuffer) null);
            }
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private int getDepthInternalFormat(int srcDepthTex, int w, int h) {
        if (srcDepthTex <= 0) return GL14.GL_DEPTH_COMPONENT24;
        if (srcDepthTex == cachedSrcDepthTex && w == cachedSrcDepthW && h == cachedSrcDepthH) {
            return cachedDepthFmt;
        }
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prev9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcDepthTex);
        int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev9);
        GL13.glActiveTexture(prevActive);

        cachedSrcDepthTex = srcDepthTex;
        cachedSrcDepthW = w;
        cachedSrcDepthH = h;
        cachedDepthFmt = (fmt != 0) ? fmt : GL14.GL_DEPTH_COMPONENT24;
        return cachedDepthFmt;
    }

    private static int createDepthTex(int w, int h, int internalFmt) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int id = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            int format;
            int type;
            if (internalFmt == GL30.GL_DEPTH24_STENCIL8) {
                format = GL30.GL_DEPTH_STENCIL;
                type   = GL30.GL_UNSIGNED_INT_24_8;
            } else if (internalFmt == GL30.GL_DEPTH32F_STENCIL8) {
                format = GL30.GL_DEPTH_STENCIL;
                type   = GL30.GL_FLOAT_32_UNSIGNED_INT_24_8_REV;
            } else {
                format = GL11.GL_DEPTH_COMPONENT;
                type   = GL11.GL_FLOAT;
            }
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, format, type, (ByteBuffer) null);
            }
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
        }
        return id;
    }

    private boolean ensureSnapshots(int w, int h, int srcDepthTex, int prevDrawFbo, int prevReadFbo) {
        w = Math.max(64, w);
        h = Math.max(64, h);
        int depthFmt = getDepthInternalFormat(srcDepthTex, w, h);
        if (opaqueFbo != 0 && transDepthFbo != 0 && snapW == w && snapH == h && snapDepthFmt == depthFmt) {
            return true;
        }

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        if (opaqueColorTex != 0) { GL11.glDeleteTextures(opaqueColorTex); opaqueColorTex = 0; }
        if (opaqueDepthTex != 0) { GL11.glDeleteTextures(opaqueDepthTex); opaqueDepthTex = 0; }
        if (opaqueFbo != 0)      { GL30.glDeleteFramebuffers(opaqueFbo); opaqueFbo = 0; }
        if (transDepthTex != 0)  { GL11.glDeleteTextures(transDepthTex); transDepthTex = 0; }
        if (transDepthFbo != 0)  { GL30.glDeleteFramebuffers(transDepthFbo); transDepthFbo = 0; }

        boolean isDepthStencil = (depthFmt == GL30.GL_DEPTH24_STENCIL8 || depthFmt == GL30.GL_DEPTH32F_STENCIL8);
        int depthAttach = isDepthStencil ? GL30.GL_DEPTH_STENCIL_ATTACHMENT : GL30.GL_DEPTH_ATTACHMENT;

        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            opaqueColorTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColorTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            }
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
        }

        opaqueDepthTex = createDepthTex(w, h, depthFmt);
        opaqueFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, opaqueFbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, opaqueColorTex, 0);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, depthAttach, GL11.GL_TEXTURE_2D, opaqueDepthTex, 0);
        int st1 = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);

        transDepthTex = createDepthTex(w, h, depthFmt);
        transDepthFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, transDepthFbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, depthAttach, GL11.GL_TEXTURE_2D, transDepthTex, 0);
        GL11.glDrawBuffer(GL11.GL_NONE);
        GL11.glReadBuffer(GL11.GL_NONE);
        int st2 = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        GL13.glActiveTexture(prevActive);

        if (st1 != GL30.GL_FRAMEBUFFER_COMPLETE || st2 != GL30.GL_FRAMEBUFFER_COMPLETE) {
            return false;
        }
        snapW = w;
        snapH = h;
        snapDepthFmt = depthFmt;
        return true;
    }

    private void sampleWaterColumn(WorldChunk chunk, int wx, int wz, int seaLevel, int bottomY, float[] outArr, int outIdx) {
        float topY = DRY_SENTINEL;
        float botY = DRY_SENTINEL;
        int lx = wx & 15;
        int lz = wz & 15;
        int mb = chunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING, lx, lz);
        if (mb >= bottomY) {
            int y = Math.max(bottomY, mb - 1);
            for (int step = 0; step < 24 && y >= bottomY; step++) {
                mutablePos.set(wx, y, wz);
                FluidState fs = chunk.getFluidState(mutablePos);
                if (fs.isIn(FluidTags.WATER)) {
                    topY = (float) y + fs.getHeight();
                    botY = (float) bottomY;
                    break;
                }
                BlockState bs = chunk.getBlockState(mutablePos);
                if (bs.isAir() || bs.isIn(BlockTags.LEAVES) || bs.isIn(BlockTags.LOGS) || !bs.isOpaque()) {
                    y--;
                } else {
                    break;
                }
            }
            if (topY < -500.0f && mb >= seaLevel) {
                mutablePos.set(wx, seaLevel - 1, wz);
                FluidState fsSea = chunk.getFluidState(mutablePos);
                if (fsSea.isIn(FluidTags.WATER)) {
                    topY = (float) (seaLevel - 1) + fsSea.getHeight();
                    botY = (float) bottomY;
                }
            }
        }
        outArr[outIdx]     = topY;
        outArr[outIdx + 1] = botY;
    }

    private void updateWaterMapIfNeeded(ClientWorld world, float camX, float camZ) {
        if (world == null) return;
        long now = System.nanoTime();
        int snapX = (int) Math.floor(camX);
        int snapZ = (int) Math.floor(camZ);
        boolean worldChanged = (world != lastWmWorld) || Float.isNaN(wmCenterX);
        boolean moved = false;
        if (!worldChanged) {
            float dx = snapX - wmCenterX;
            float dz = snapZ - wmCenterZ;
            moved = (dx * dx + dz * dz >= 144.0f);
        }
        boolean retryUnloaded = !worldChanged && wmHadUnloaded && (now - lastWmUpdateNanos) > 250_000_000L;
        boolean fullRefresh   = !worldChanged && (now - lastFullRefreshNanos) > 12_000_000_000L;
        boolean localRefresh  = !worldChanged && !moved && !retryUnloaded && !fullRefresh
            && (now - lastLocalRefreshNanos) > 500_000_000L;

        if (!worldChanged && !moved && !retryUnloaded && !fullRefresh && !localRefresh) return;

        int seaLevel = world.getSeaLevel();
        int bottomY  = world.getBottomY();

        // Fast 500ms local 29x29 refresh around the player so placed/broken water updates immediately
        if (localRefresh) {
            lastLocalRefreshNanos = now;
            int cxIdx = snapX - wmStartX;
            int czIdx = snapZ - wmStartZ;
            int x0 = Math.max(0, cxIdx - LOCAL_REFRESH_RAD);
            int z0 = Math.max(0, czIdx - LOCAL_REFRESH_RAD);
            int x1 = Math.min(WM_RES - 1, cxIdx + LOCAL_REFRESH_RAD);
            int z1 = Math.min(WM_RES - 1, czIdx + LOCAL_REFRESH_RAD);
            int rw = x1 - x0 + 1;
            int rh = z1 - z0 + 1;
            if (rw <= 0 || rh <= 0) return;

            localWaterBuf.clear();
            int cachedCx = Integer.MIN_VALUE, cachedCz = Integer.MIN_VALUE;
            WorldChunk cachedChunk = null;
            for (int iz = z0; iz <= z1; iz++) {
                int wz = wmStartZ + iz;
                int cz = wz >> 4;
                int rowOff = iz * WM_RES;
                for (int ix = x0; ix <= x1; ix++) {
                    int wx = wmStartX + ix;
                    int cx = wx >> 4;
                    if (cx != cachedCx || cz != cachedCz) {
                        cachedCx = cx; cachedCz = cz;
                        cachedChunk = world.isChunkLoaded(cx, cz) ? world.getChunk(cx, cz) : null;
                    }
                    int dst = (rowOff + ix) * 2;
                    if (cachedChunk != null) {
                        sampleWaterColumn(cachedChunk, wx, wz, seaLevel, bottomY, wmCache, dst);
                    } else {
                        wmCache[dst] = UNLOADED_SENTINEL;
                        wmCache[dst + 1] = UNLOADED_SENTINEL;
                    }
                    localWaterBuf.put(wmCache[dst]).put(wmCache[dst + 1]);
                }
            }
            localWaterBuf.flip();

            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterMapTex);
                try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                    GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, x0, z0, rw, rh, GL30.GL_RG, GL11.GL_FLOAT, localWaterBuf);
                }
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
                GL13.glActiveTexture(prevActive);
            }
            return;
        }

        int half = WM_RES / 2;
        int newStartX = (moved || worldChanged || fullRefresh) ? (snapX - half) : wmStartX;
        int newStartZ = (moved || worldChanged || fullRefresh) ? (snapZ - half) : wmStartZ;

        boolean canShift = !worldChanged && !fullRefresh && wmStartX != Integer.MIN_VALUE;
        if (canShift) {
            int shiftX = newStartX - wmStartX;
            int shiftZ = newStartZ - wmStartZ;
            if (Math.abs(shiftX) >= WM_RES || Math.abs(shiftZ) >= WM_RES) {
                canShift = false;
            } else if (shiftX != 0 || shiftZ != 0) {
                for (int iz = 0; iz < WM_RES; iz++) {
                    int oz = iz + shiftZ;
                    int dstRow = iz * WM_RES * 2;
                    if (oz < 0 || oz >= WM_RES) {
                        for (int ix = 0; ix < WM_RES * 2; ix++) wmScratch[dstRow + ix] = UNLOADED_SENTINEL;
                        continue;
                    }
                    int srcRow = oz * WM_RES * 2;
                    for (int ix = 0; ix < WM_RES; ix++) {
                        int ox = ix + shiftX;
                        int d = dstRow + ix * 2;
                        if (ox < 0 || ox >= WM_RES) {
                            wmScratch[d] = UNLOADED_SENTINEL;
                            wmScratch[d + 1] = UNLOADED_SENTINEL;
                        } else {
                            int s = srcRow + ox * 2;
                            wmScratch[d] = wmCache[s];
                            wmScratch[d + 1] = wmCache[s + 1];
                        }
                    }
                }
                System.arraycopy(wmScratch, 0, wmCache, 0, wmCache.length);
            }
        }

        lastWmWorld = world;
        wmStartX = newStartX;
        wmStartZ = newStartZ;
        wmCenterX = (float) (newStartX + half);
        wmCenterZ = (float) (newStartZ + half);
        lastWmUpdateNanos = now;
        lastLocalRefreshNanos = now;
        if (worldChanged || fullRefresh) lastFullRefreshNanos = now;

        boolean hadUnloaded = false;
        int cachedCx = Integer.MIN_VALUE, cachedCz = Integer.MIN_VALUE;
        WorldChunk cachedChunk = null;

        for (int iz = 0; iz < WM_RES; iz++) {
            int wz = newStartZ + iz;
            int cz = wz >> 4;
            int rowOff = iz * WM_RES;
            for (int ix = 0; ix < WM_RES; ix++) {
                int dst = (rowOff + ix) * 2;
                if (canShift && wmCache[dst] > -1500.0f) continue; // Already loaded & valid

                int wx = newStartX + ix;
                int cx = wx >> 4;
                if (cx != cachedCx || cz != cachedCz) {
                    cachedCx = cx; cachedCz = cz;
                    cachedChunk = world.isChunkLoaded(cx, cz) ? world.getChunk(cx, cz) : null;
                }
                if (cachedChunk != null) {
                    sampleWaterColumn(cachedChunk, wx, wz, seaLevel, bottomY, wmCache, dst);
                } else {
                    wmCache[dst] = UNLOADED_SENTINEL;
                    wmCache[dst + 1] = UNLOADED_SENTINEL;
                    hadUnloaded = true;
                }
            }
        }
        wmHadUnloaded = hadUnloaded;

        waterMapBuf.clear();
        waterMapBuf.put(wmCache);
        waterMapBuf.flip();

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterMapTex);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, WM_RES, WM_RES, GL30.GL_RG, GL11.GL_FLOAT, waterMapBuf);
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
        }
    }

    private void updateKelvinWakes(ClientWorld world, float camX, float camZ) {
        long now = System.nanoTime();
        boolean paused = (MinecraftClient.getInstance() != null && MinecraftClient.getInstance().isPaused());
        float dt = (paused || lastWakeNanos == 0L) ? (paused ? 0.0f : 0.016f) : Math.min((now - lastWakeNanos) * 1e-9f, 0.12f);
        lastWakeNanos = now;

        for (int i = 0; i < MAX_TRAIL_WAKES; i++) {
            if (trailStrength[i] > 0.0f) {
                trailAge[i] += dt;
                if (trailAge[i] > 4.5f) {
                    trailStrength[i] = 0.0f;
                }
            }
        }

        liveWakeCount = 0;
        if (world == null) return;

        trailEmitAccum += dt;
        boolean emitTrail = trailEmitAccum >= 0.16f;
        if (emitTrail) trailEmitAccum = 0.0f;

        for (Entity e : world.getEntities()) {
            boolean isBoat = (e instanceof BoatEntity);
            boolean isPlayer = (e instanceof PlayerEntity);
            if (!isBoat && !e.isTouchingWater()) continue;
            if (!isBoat && !isPlayer && (e.isSubmergedInWater() || e.getHeight() < 0.85f)) continue;

            Vec3d pos = e.getPos();
            double dx = pos.x - camX;
            double dz = pos.z - camZ;
            if (dx * dx + dz * dz > 48.0 * 48.0) continue;

            if (!isBoat) {
                mutablePos.set((int) Math.floor(pos.x), (int) Math.floor(pos.y + 1.15), (int) Math.floor(pos.z));
                if (!world.getFluidState(mutablePos).isEmpty()) continue;
            }

            Vec3d vel = e.getVelocity();
            float speed = (float) Math.hypot(vel.x, vel.z);
            if (speed < 0.035f) continue;

            float dirX = (float) (vel.x / speed);
            float dirZ = (float) (vel.z / speed);
            float width = Math.max(e.getWidth(), isBoat ? 1.35f : 0.65f);

            if (liveWakeCount < MAX_LIVE_WAKES) {
                int o = liveWakeCount * 4;
                liveWakePos[o]     = (float) pos.x;
                liveWakePos[o + 1] = (float) pos.z;
                liveWakePos[o + 2] = speed * 3.2f;
                liveWakePos[o + 3] = width;
                liveWakeDir[o]     = dirX;
                liveWakeDir[o + 1] = dirZ;
                liveWakeDir[o + 2] = 1.0f;
                liveWakeDir[o + 3] = 0.0f;
                liveWakeCount++;
            }

            if (emitTrail) {
                trailX[trailCursor] = (float) pos.x;
                trailZ[trailCursor] = (float) pos.z;
                trailAge[trailCursor] = 0.0f;
                trailStrength[trailCursor] = Math.min(1.0f, speed * 4.5f);
                trailCursor = (trailCursor + 1) % MAX_TRAIL_WAKES;
            }
        }
    }

    public void captureOpaqueSnapshot(SkySpectrumController spectrum, Camera camera) {
        captureOpaqueSnapshot(spectrum, camera, false);
    }

    public void captureOpaqueSnapshot(SkySpectrumController spectrum, Camera camera, boolean forceCapture) {
        opaqueCaptured = false;
        opaqueColorLit = false;
        if (!forceCapture && spectrum.waterMode == 2 && spectrum.giMode == 0 && spectrum.wetMode == 2 && spectrum.hazeDensity <= 0.005f && spectrum.syncWorldTime) return;
        if (camera.getSubmersionType() == CameraSubmersionType.LAVA || camera.getSubmersionType() == CameraSubmersionType.POWDER_SNOW) return;

        int srcDepth = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
        if (srcDepth <= 0) return;

        ensureInit();
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        if (viewport[2] <= 0 || viewport[3] <= 0) return;

        if (!ensureSnapshots(viewport[2], viewport[3], srcDepth, prevDrawFbo, prevReadFbo)) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, opaqueFbo);
        GL30.glBlitFramebuffer(
            viewport[0], viewport[1], viewport[0] + viewport[2], viewport[1] + viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT,
            GL11.GL_NEAREST
        );

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        opaqueCaptured = true;
    }

    /** Refreshes opaqueColorTex with post-GI / post-point-light / post-haze framebuffer so water SSR & beds match! */
    public void captureLitOpaqueColor() {
        if (!opaqueCaptured || opaqueFbo == 0) return;
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        if (viewport[2] != snapW || viewport[3] != snapH) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, opaqueFbo);
        GL30.glBlitFramebuffer(
            viewport[0], viewport[1], viewport[0] + viewport[2], viewport[1] + viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_COLOR_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        opaqueColorLit = true;
    }

    public void renderWaterPass(
        ClientWorld world,
        Camera camera,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        TerrainShadowPass terrainShadowPass,
        CloudTextures cloudTextures,
        CloudMap2D midCloudsMap,
        CloudMap2D highCloudsMap,
        Matrix4f projMat,
        Matrix4f viewMat,
        float elapsedSec
    ) {
        if (!isReadyToRender(spectrum, camera)) return;

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        if (viewport[2] != snapW || viewport[3] != snapH) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, transDepthFbo);
        GL30.glBlitFramebuffer(
            viewport[0], viewport[1], viewport[0] + viewport[2], viewport[1] + viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_DEPTH_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);

        Vec3d cam = camera.getPos();
        float camX = (float) cam.x;
        float camY = (float) cam.y;
        float camZ = (float) cam.z;

        saveMcTextureUnits();
        try {
            updateWaterMapIfNeeded(world, camX, camZ);
            updateKelvinWakes(world, camX, camZ);

            int activeTrailCount = 0;
            for (int i = 0; i < MAX_TRAIL_WAKES; i++) {
                if (trailStrength[i] > 0.005f) {
                    int o = activeTrailCount * 4;
                    trailUniforms[o]     = trailX[i];
                    trailUniforms[o + 1] = trailZ[i];
                    trailUniforms[o + 2] = trailAge[i];
                    trailUniforms[o + 3] = trailStrength[i];
                    activeTrailCount++;
                }
            }

            invProj.set(projMat).invert();
            invView.set(viewMat).invert();

            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_GREATER);
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.disableBlend();

            cloudTextures.bindWeather(0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColorTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepthTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, transDepthTex);
            midCloudsMap.bind(4);
            highCloudsMap.bind(5);
            cloudTextures.bindWaterDeriv(7);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getCloudShadowTex());
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterMapTex);

            waterShader.bind();
            waterShader.setUniform1i("uCloudWeatherMap", 0);
            waterShader.setUniform1i("uOpaqueColorTex", 1);
            waterShader.setUniform1i("uOpaqueDepthTex", 2);
            waterShader.setUniform1i("uTransDepthTex", 3);
            waterShader.setUniform1i("uMidClouds2D", 4);
            waterShader.setUniform1i("uHighClouds2D", 5);
            waterShader.setUniform1i("uWaterDerivMap", 7);
            waterShader.setUniform1i("uCloudShadowMap", 8);
            waterShader.setUniform1i("uWaterHeightmap", 9);
            GL13.glActiveTexture(GL13.GL_TEXTURE6);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getHeightmapTex());
            waterShader.setUniform1i("uWorldHeightmap", 6);
            GL13.glActiveTexture(GL13.GL_TEXTURE10);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getTerrainShadowTex());
            waterShader.setUniform1i("uTerrainShadowMap", 10);
            waterShader.setUniform2f("uHeightCenterXZ", terrainShadowPass.getHeightCenterX(), terrainShadowPass.getHeightCenterZ());
            waterShader.setUniform1f("uHeightSpan", terrainShadowPass.getHeightSpan());

            waterShader.setUniformMatrix4f("uProj", projMat);
            waterShader.setUniform2f("uDepthLin", 2.0f * invProj.m23(), invProj.m33() - invProj.m23());
            waterShader.setUniformMatrix4f("uInvProj", invProj);
            waterShader.setUniformMatrix4f("uViewMat", viewMat);
            waterShader.setUniformMatrix4f("uInvViewMat", invView);

            waterShader.setUniform3f("uCamPos", camX, camY, camZ);
            waterShader.setUniform1f("uTime", elapsedSec);
            waterShader.setUniform3f("uCloudWind", uniforms.getWindOffsetX(), 0.0f, uniforms.getWindOffsetZ());
            waterShader.setUniform3f("uCloudSeed", uniforms.cloudSeedX, uniforms.cloudSeedZ, uniforms.cloudSeedHash);
            waterShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
            waterShader.setUniform3f("uSunColor", uniforms.sunColor.x, uniforms.sunColor.y, uniforms.sunColor.z);
            waterShader.setUniform3f("uSkyZenith", uniforms.skyZenith.x, uniforms.skyZenith.y, uniforms.skyZenith.z);
            waterShader.setUniform3f("uSkyMid", uniforms.skyMid.x, uniforms.skyMid.y, uniforms.skyMid.z);
            waterShader.setUniform3f("uSkyHorizon", uniforms.skyHorizon.x, uniforms.skyHorizon.y, uniforms.skyHorizon.z);
            waterShader.setUniform3f("uSkyHorizonWarm", uniforms.skyHorizonWarm.x, uniforms.skyHorizonWarm.y, uniforms.skyHorizonWarm.z);
            waterShader.setUniform3f("uHorizonFogCol", spectrum.activeFogColor.x, spectrum.activeFogColor.y, spectrum.activeFogColor.z);
            waterShader.setUniform3f("uUnderwaterFogCol", spectrum.activeUnderwaterFogColor.x, spectrum.activeUnderwaterFogColor.y, spectrum.activeUnderwaterFogColor.z);

            waterShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
            waterShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
            waterShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
            waterShader.setUniform1i("uPointLightCount", OptimPostPass.activePointLightCount);
            if (OptimPostPass.activePointLightCount > 0) {
                waterShader.setUniform4fv("uPointLightPos", OptimPostPass.activePointLightPos);
                waterShader.setUniform4fv("uPointLightCol", OptimPostPass.activePointLightCol);
            }
            org.joml.Vector3f sLin = uniforms.getSunLin();
            waterShader.setUniform3f("uSunLin", sLin.x, sLin.y, sLin.z);
            uniforms.uploadHazeUniforms(waterShader, camY, (world != null) ? (float) world.getSeaLevel() : 63.0f, uniforms.hazeDensity);
            waterShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
            waterShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
            waterShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            waterShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            waterShader.setUniform1f("uRainMorph", Math.max(uniforms.rainMorph, (world != null) ? world.getRainGradient(0.0f) : 0.0f));
            waterShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
            waterShader.setUniform1f("uFogEnd", Math.max(RenderSystem.getShaderFogEnd(), 16.0f));
            waterShader.setUniform1i("uWaterMode", spectrum.waterMode);
            waterShader.setUniform1i("uCameraUnderwater", camera.getSubmersionType() == CameraSubmersionType.WATER ? 1 : 0);
            waterShader.setUniform1i("uOpaqueAlreadyLit", opaqueColorLit ? 1 : 0);

            waterShader.setUniform2f("uShadowCenterXZ", terrainShadowPass.getShadowCenterX(), terrainShadowPass.getShadowCenterZ());
            waterShader.setUniform1f("uShadowSpan", terrainShadowPass.getShadowSpan());
            waterShader.setUniform1f("uShadowRefY", terrainShadowPass.getShadowRefY());
            waterShader.setUniform2f("uWaterMapCenterXZ", Float.isNaN(wmCenterX) ? camX : wmCenterX, Float.isNaN(wmCenterZ) ? camZ : wmCenterZ);
            waterShader.setUniform1f("uWaterMapSpan", WM_SPAN);
            waterShader.setUniform1f("uSeaLevel", world != null ? (float) world.getSeaLevel() : 63.0f);

            waterShader.setUniform1i("uLiveWakeCount", liveWakeCount);
            if (liveWakeCount > 0) {
                waterShader.setUniform4fv("uLiveWakePos", liveWakePos);
                waterShader.setUniform4fv("uLiveWakeDir", liveWakeDir);
            }
            waterShader.setUniform1i("uTrailWakeCount", activeTrailCount);
            if (activeTrailCount > 0) {
                waterShader.setUniform4fv("uTrailWakes", trailUniforms);
            }

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            waterShader.unbind();
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE10);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE7);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE6);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE5);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE4);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            restoreMcTextureUnits();

            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.enableCull();
            BufferRenderer.resetCurrentVertexBuffer();
            GlStateManager._glUseProgram(0);
        }
    }

    public boolean hasOpaqueSnapshot() { return opaqueCaptured && opaqueColorTex != 0 && opaqueDepthTex != 0; }
    public int getOpaqueColorTex()     { return opaqueColorTex; }
    public int getOpaqueDepthTex()     { return opaqueDepthTex; }
    public int getTransDepthTex()      { return transDepthTex; }
    public int getSnapW()              { return snapW; }
    public int getSnapH()              { return snapH; }
}