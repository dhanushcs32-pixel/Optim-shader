package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.BlockState;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * Deferred Terrain Shadow & Relief Pass:
 * 1. Texel-snapped 256x256 R8 Slanted Cloud Shadow Map
 * 2. Fast 256x256 1-block RGBA16F World Heightmap (1-step ocean break, lazy block-light)
 * 3. Event-driven 256x256 RGBA16F World-Space Terrain Shadow Horizon Map (72 gap-free steps)
 * 4. Half-Res Unified Direct-Sun Relief + Analytical GTAO + Clip-Space SSSS + Bilateral Denoise
 */
public class TerrainShadowPass {
    private static final int SHADOW_RES = 256;
    private static final float SHADOW_SPAN = 3200.0f;
    private static final float SHADOW_TEXEL = SHADOW_SPAN / SHADOW_RES;

    private static final int HM_RES = 256;
    private static final float HM_STEP = 1.0f;
    private static final float HM_SPAN = HM_RES * HM_STEP;

    private SkyShaderProgram bakeShader;
    private SkyShaderProgram terrainShadowBakeShader;
    private SkyShaderProgram lightingShader;
    private SkyShaderProgram bilateralShader;
    private SkyShaderProgram compositeShader;

    private int shadowFbo = 0;
    private int shadowTex = 0;
    private int terrainShadowFbo = 0;
    private int terrainShadowTex = 0;

    private int fxFbo = 0;
    private int fxTex = 0;
    private int blurFbo = 0;
    private int blurTex = 0;
    private int fxW = 0;
    private int fxH = 0;

    private static final float HM_UNLOADED = -2000.0f;
    private int heightmapTex = 0;
    private FloatBuffer heightmapBuf = null;
    private final float[] hmCache = new float[HM_RES * HM_RES * 4];
    private final float[] hmScratch = new float[HM_RES * HM_RES * 4];
    private ClientWorld lastHmWorld = null;
    private float hmCenterX = Float.NaN;
    private float hmCenterZ = Float.NaN;
    private int hmStartX = Integer.MIN_VALUE;
    private int hmStartZ = Integer.MIN_VALUE;
    private boolean hmHadUnloaded = false;
    private long lastHmUpdateNanos = 0L;
    private long lastHmFullNanos = 0L;
    private boolean lastHmHadBlockLight = false;
    private int hmRevision = 0;
    private final BlockPos.Mutable mutablePos = new BlockPos.Mutable();

    private int lastTerrBakeHmRev = -1;
    private float lastTerrSunX = Float.NaN, lastTerrSunY = Float.NaN, lastTerrSunZ = Float.NaN;
    private boolean cloudShadowClearedAtNight = false;

    private final Matrix4f invProj = new Matrix4f();
    private final Matrix4f invView = new Matrix4f();
    private final Vector3f viewSunDir = new Vector3f();

    private boolean readyThisFrame = false;
    private float lastShadowCenterX = 0.0f;
    private float lastShadowCenterZ = 0.0f;
    private float lastShadowRefY = 192.0f;

    public void ensureInit() {
        if (bakeShader != null) return;
        bakeShader              = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/cloud_shadow_bake.fsh");
        terrainShadowBakeShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_shadow_bake.fsh");
        lightingShader          = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_lighting.fsh");
        bilateralShader         = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_bilateral.fsh");
        compositeShader         = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_composite.fsh");

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            int prevTex8 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                shadowTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, SHADOW_RES, SHADOW_RES, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
                }
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex8);
            }

            shadowFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, shadowTex, 0);
            if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                GL30.glDeleteFramebuffers(shadowFbo);
                shadowFbo = 0;
            }

            GL13.glActiveTexture(GL13.GL_TEXTURE10);
            int prevTex10 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                terrainShadowTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, HM_RES, HM_RES, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
                }
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex10);
            }

            terrainShadowFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, terrainShadowFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, terrainShadowTex, 0);
            if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                GL30.glDeleteFramebuffers(terrainShadowFbo);
                terrainShadowFbo = 0;
            }

            heightmapBuf = MemoryUtil.memAllocFloat(HM_RES * HM_RES * 4);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try {
                heightmapTex = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                    GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, HM_RES, HM_RES, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
                }
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            }
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private boolean ensureHalfResFbos(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        int targetW = Math.max(64, fullW / 2);
        int targetH = Math.max(64, fullH / 2);
        if (fxFbo != 0 && blurFbo != 0 && fxW == targetW && fxH == targetH) {
            return true;
        }
        if (fxTex != 0)   { GL11.glDeleteTextures(fxTex); fxTex = 0; }
        if (fxFbo != 0)   { GL30.glDeleteFramebuffers(fxFbo); fxFbo = 0; }
        if (blurTex != 0) { GL11.glDeleteTextures(blurTex); blurTex = 0; }
        if (blurFbo != 0) { GL30.glDeleteFramebuffers(blurFbo); blurFbo = 0; }

        fxTex = createRgba8Tex(targetW, targetH);
        fxFbo = createFbo(fxTex);
        blurTex = createRgba8Tex(targetW, targetH);
        blurFbo = createFbo(blurTex);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);

        if (fxFbo == 0 || blurFbo == 0) return false;
        fxW = targetW;
        fxH = targetH;
        return true;
    }

    private static int createRgba8Tex(int w, int h) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int id = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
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
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
        }
        return id;
    }

    private static int createFbo(int texId) {
        int fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texId, 0);
        if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GL30.glDeleteFramebuffers(fbo);
            return 0;
        }
        return fbo;
    }

    private void updateHeightmapIfNeeded(ClientWorld world, float camX, float camZ, boolean needBlockLight) {
        if (world == null) return;
        long now = System.nanoTime();
        int snapX = (int) Math.floor(camX);
        int snapZ = (int) Math.floor(camZ);
        boolean worldChanged = (world != lastHmWorld) || Float.isNaN(hmCenterX);
        boolean moved = false;
        if (!worldChanged) {
            float dx = snapX - hmCenterX;
            float dz = snapZ - hmCenterZ;
            moved = (dx * dx + dz * dz >= 256.0f);
        }
        boolean modeNeedBl    = !worldChanged && (needBlockLight && !lastHmHadBlockLight);
        boolean retryUnloaded = !worldChanged && hmHadUnloaded && (now - lastHmUpdateNanos) > 250_000_000L;
        boolean fullRefresh   = !worldChanged && (now - lastHmFullNanos) > 8_000_000_000L;
        if (!worldChanged && !moved && !modeNeedBl && !retryUnloaded && !fullRefresh) return;

        int half = HM_RES / 2;
        int newStartX = (moved || worldChanged || fullRefresh || modeNeedBl) ? (snapX - half) : hmStartX;
        int newStartZ = (moved || worldChanged || fullRefresh || modeNeedBl) ? (snapZ - half) : hmStartZ;

        boolean canShift = !worldChanged && !fullRefresh && !modeNeedBl && hmStartX != Integer.MIN_VALUE;
        if (canShift) {
            int shiftX = newStartX - hmStartX;
            int shiftZ = newStartZ - hmStartZ;
            if (Math.abs(shiftX) >= HM_RES || Math.abs(shiftZ) >= HM_RES) {
                canShift = false;
            } else if (shiftX != 0 || shiftZ != 0) {
                for (int iz = 0; iz < HM_RES; iz++) {
                    int oz = iz + shiftZ;
                    int dstRow = iz * HM_RES * 4;
                    if (oz < 0 || oz >= HM_RES) {
                        for (int ix = 0; ix < HM_RES; ix++) {
                            int d = dstRow + ix * 4;
                            hmScratch[d] = HM_UNLOADED; hmScratch[d + 1] = 0.0f; hmScratch[d + 2] = HM_UNLOADED; hmScratch[d + 3] = 0.0f;
                        }
                        continue;
                    }
                    int srcRow = oz * HM_RES * 4;
                    for (int ix = 0; ix < HM_RES; ix++) {
                        int ox = ix + shiftX;
                        int d = dstRow + ix * 4;
                        if (ox < 0 || ox >= HM_RES) {
                            hmScratch[d] = HM_UNLOADED; hmScratch[d + 1] = 0.0f; hmScratch[d + 2] = HM_UNLOADED; hmScratch[d + 3] = 0.0f;
                        } else {
                            int s = srcRow + ox * 4;
                            hmScratch[d]     = hmCache[s];
                            hmScratch[d + 1] = hmCache[s + 1];
                            hmScratch[d + 2] = hmCache[s + 2];
                            hmScratch[d + 3] = hmCache[s + 3];
                        }
                    }
                }
                System.arraycopy(hmScratch, 0, hmCache, 0, hmCache.length);
            }
        }

        lastHmWorld = world;
        hmStartX = newStartX;
        hmStartZ = newStartZ;
        hmCenterX = (float) (newStartX + half);
        hmCenterZ = (float) (newStartZ + half);
        lastHmUpdateNanos = now;
        if (worldChanged || fullRefresh || modeNeedBl) lastHmFullNanos = now;
        lastHmHadBlockLight = needBlockLight;
        hmRevision++;

        int bottomY = world.getBottomY();
        int cachedCx = Integer.MIN_VALUE;
        int cachedCz = Integer.MIN_VALUE;
        WorldChunk cachedChunk = null;
        boolean hadUnloaded = false;

        for (int iz = 0; iz < HM_RES; iz++) {
            int wz = newStartZ + iz;
            int cz = wz >> 4;
            int lz = wz & 15;
            int rowOff = iz * HM_RES;
            for (int ix = 0; ix < HM_RES; ix++) {
                int dst = (rowOff + ix) * 4;
                if (canShift && hmCache[dst] > -1500.0f) continue;

                int wx = newStartX + ix;
                int cx = wx >> 4;
                if (cx != cachedCx || cz != cachedCz) {
                    cachedCx = cx;
                    cachedCz = cz;
                    cachedChunk = world.isChunkLoaded(cx, cz) ? world.getChunk(cx, cz) : null;
                }
                if (cachedChunk != null) {
                    int mb = cachedChunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING, wx & 15, lz);
                    int y = Math.max(bottomY, mb - 1);
                    float solidTopY = (float) bottomY;
                    float occTopY = -1000.0f;
                    float isCanopy = 0.0f;
                    boolean hitWater = false;

                    for (int step = 0; step < 24 && y >= bottomY; step++) {
                        mutablePos.set(wx, y, wz);
                        BlockState bs = cachedChunk.getBlockState(mutablePos);
                        if (bs.isAir()) {
                            y--;
                            continue;
                        }
                        if (!bs.getFluidState().isEmpty()) {
                            solidTopY = (float) y + 0.20f;
                            if (occTopY < -500.0f) occTopY = solidTopY;
                            hitWater = true;
                            break;
                        }
                        boolean leaves = bs.isIn(BlockTags.LEAVES);
                        boolean logs = bs.isIn(BlockTags.LOGS);
                        boolean opaque = bs.isOpaque();
                        if (occTopY < -500.0f && (opaque || leaves || logs)) {
                            occTopY = (float) (y + 1);
                            isCanopy = leaves ? 1.0f : 0.0f;
                        }
                        if (leaves || logs || !opaque) {
                            y--;
                        } else {
                            solidTopY = (float) (y + 1);
                            break;
                        }
                    }
                    if (!hitWater && occTopY < -500.0f) occTopY = solidTopY;

                    float blNorm = 0.0f;
                    if (needBlockLight && !hitWater) {
                        mutablePos.set(wx, (int) solidTopY, wz);
                        blNorm = world.getLightLevel(LightType.BLOCK, mutablePos) * (1.0f / 15.0f);
                    }
                    hmCache[dst]     = solidTopY;
                    hmCache[dst + 1] = blNorm;
                    hmCache[dst + 2] = occTopY;
                    hmCache[dst + 3] = isCanopy;
                } else {
                    hmCache[dst]     = HM_UNLOADED;
                    hmCache[dst + 1] = 0.0f;
                    hmCache[dst + 2] = HM_UNLOADED;
                    hmCache[dst + 3] = 0.0f;
                    hadUnloaded = true;
                }
            }
        }
        hmHadUnloaded = hadUnloaded;

        heightmapBuf.clear();
        heightmapBuf.put(hmCache);
        heightmapBuf.flip();

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, HM_RES, HM_RES, GL11.GL_RGBA, GL11.GL_FLOAT, heightmapBuf);
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
        }
    }

    public void renderOffscreen(
        ClientWorld world,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        Matrix4f projMat,
        Matrix4f viewMat,
        float camX, float camY, float camZ,
        int sceneDepthTex,
        int fullW, int fullH,
        int prevDrawFbo, int prevReadFbo
    ) {
        readyThisFrame = false;
        ensureInit();
        boolean needHm = (spectrum.terrainFxMode != 2) || (spectrum.giMode != 0) || (spectrum.waterMode != 2)
            || (uniforms.terrainWetness > 0.015f) || (uniforms.hazeDensity > 0.005f) || (uniforms.manualSpectrum > 0.01f);
        boolean needBlockLight = (uniforms.manualSpectrum > 0.01f && Math.max(uniforms.nightFactor, uniforms.twilightDark) > 0.01f);
        if (needHm) {
            updateHeightmapIfNeeded(world, camX, camZ, needBlockLight);
        }
        if (spectrum.terrainFxMode == 2 || sceneDepthTex <= 0) return;

        if (!ensureHalfResFbos(fullW, fullH, prevDrawFbo, prevReadFbo)) return;

        float shadowCenterX = (float) Math.floor(camX / SHADOW_TEXEL) * SHADOW_TEXEL;
        float shadowCenterZ = (float) Math.floor(camZ / SHADOW_TEXEL) * SHADOW_TEXEL;
        float shadowRefY;
        if (uniforms.cloudGenus == SkySpectrumController.GENUS_AUTO || uniforms.cloudGenus == 2) {
            boolean rainActive = (uniforms.cloudGenus == SkySpectrumController.GENUS_AUTO)
                && (uniforms.frontStrength > 0.01f || uniforms.rainMorph > 0.01f);
            if (rainActive) {
                shadowRefY = (uniforms.lowGenus >= 0) ? Math.min(uniforms.lowAlt, 162.0f) : 162.0f;
            } else if (uniforms.lowGenus >= 0) {
                shadowRefY = uniforms.lowAlt;
            } else if (uniforms.midGenus >= 6 && uniforms.midOp > 0.01f) {
                shadowRefY = uniforms.midAlt;
            } else {
                shadowRefY = uniforms.lowAlt;
            }
        } else if (uniforms.cloudGenus == 6) {
            shadowRefY = 700.0f;
        } else if (uniforms.cloudGenus == 7) {
            shadowRefY = 640.0f;
        } else {
            shadowRefY = uniforms.cloudAltLow;
        }
        lastShadowCenterX = shadowCenterX;
        lastShadowCenterZ = shadowCenterZ;
        lastShadowRefY = shadowRefY;

        RenderSystem.disableDepthTest();
        RenderSystem.disableBlend();

        boolean sunUp = (uniforms.sunDir.y > 0.01f);
        if (sunUp || !cloudShadowClearedAtNight) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL11.glViewport(0, 0, SHADOW_RES, SHADOW_RES);

            bakeShader.bind();
            bakeShader.setUniform1i("uCloudWeatherMap", 0);
            bakeShader.setUniform1i("uCumulusHero3D", 3);
            bakeShader.setUniform1i("uMidClouds2D", 4);
            bakeShader.setUniform1i("uStormHero3D", 6);
            bakeShader.setUniform1i("uOvercastHero3D", 7);

            uniforms.upload(bakeShader, camX, camY, camZ);
            bakeShader.setUniform2f("uShadowCenterXZ", shadowCenterX, shadowCenterZ);
            bakeShader.setUniform1f("uShadowSpan", SHADOW_SPAN);
            bakeShader.setUniform1f("uShadowRefY", shadowRefY);

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            bakeShader.unbind();
            cloudShadowClearedAtNight = !sunUp;
        }

        // Event-driven 256x256 Shadow Horizon Map bake (only re-runs on heightmap update or sun movement!)
        boolean sunMoved = Float.isNaN(lastTerrSunX)
            || Math.abs(uniforms.sunDir.x - lastTerrSunX) > 0.004f
            || Math.abs(uniforms.sunDir.y - lastTerrSunY) > 0.004f || ((uniforms.sunDir.y > 0.015f) != (lastTerrSunY > 0.015f))
            || Math.abs(uniforms.sunDir.z - lastTerrSunZ) > 0.004f;
        if (hmRevision != lastTerrBakeHmRev || sunMoved) {
            lastTerrBakeHmRev = hmRevision;
            lastTerrSunX = uniforms.sunDir.x;
            lastTerrSunY = uniforms.sunDir.y;
            lastTerrSunZ = uniforms.sunDir.z;

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, terrainShadowFbo);
            GL11.glViewport(0, 0, HM_RES, HM_RES);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);

            terrainShadowBakeShader.bind();
            terrainShadowBakeShader.setUniform1i("uWorldHeightmap", 9);
            terrainShadowBakeShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            terrainShadowBakeShader.unbind();
        }

        invProj.set(projMat).invert();
        invView.set(viewMat).invert();
        viewMat.transformDirection(uniforms.sunDir, viewSunDir).normalize();

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepthTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE10);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowTex);

        lightingShader.bind();
        lightingShader.setUniform1i("uSceneDepthTex", 1);
        lightingShader.setUniform1i("uCloudShadowMap", 8);
        lightingShader.setUniform1i("uWorldHeightmap", 9);
        lightingShader.setUniform1i("uTerrainShadowMap", 10);

        lightingShader.setUniformMatrix4f("uProj", projMat);
        lightingShader.setUniform2f("uDepthLin", 2.0f * invProj.m23(), invProj.m33() - invProj.m23());
        lightingShader.setUniformMatrix4f("uInvProj", invProj);
        lightingShader.setUniformMatrix4f("uInvViewMat", invView);

        lightingShader.setUniform3f("uCamPos", camX, camY, camZ);
        lightingShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
        lightingShader.setUniform3f("uViewSunDir", viewSunDir.x, viewSunDir.y, viewSunDir.z);
        lightingShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
        lightingShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
        lightingShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
        lightingShader.setUniform1f("uNightFactor", uniforms.nightFactor);
        lightingShader.setUniform1f("uStormDarken", uniforms.stormDarken);

        lightingShader.setUniform2f("uShadowCenterXZ", shadowCenterX, shadowCenterZ);
        lightingShader.setUniform1f("uShadowSpan", SHADOW_SPAN);
        lightingShader.setUniform1f("uShadowRefY", shadowRefY);
        lightingShader.setUniform2f("uHeightCenterXZ", Float.isNaN(hmCenterX) ? camX : hmCenterX, Float.isNaN(hmCenterZ) ? camZ : hmCenterZ);
        lightingShader.setUniform1f("uHeightSpan", HM_SPAN);
        lightingShader.setUniform2f("uFullInvRes", 1.0f / Math.max(fullW, 1), 1.0f / Math.max(fullH, 1));
        lightingShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
        lightingShader.setUniform1f("uFogFar", Math.max(RenderSystem.getShaderFogEnd(), 64.0f));
        lightingShader.setUniform1i("uTerrainFxMode", spectrum.terrainFxMode);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        lightingShader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE10);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        if (spectrum.terrainFxMode == 0) {
            bilateralShader.bind();
            bilateralShader.setUniform1i("uTerrainFxTex", 8);

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, blurFbo);
            GL11.glViewport(0, 0, fxW, fxH);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, fxTex);
            bilateralShader.setUniform2f("uBlurDir", 1.0f / fxW, 0.0f);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
            GL11.glViewport(0, 0, fxW, fxH);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, blurTex);
            bilateralShader.setUniform2f("uBlurDir", 0.0f, 1.0f / fxH);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            bilateralShader.unbind();
        }

        readyThisFrame = true;
    }

    public void renderNetherOffscreen(
        SkySpectrumController spectrum,
        Matrix4f projMat,
        Matrix4f viewMat,
        int sceneDepthTex,
        int fullW, int fullH,
        int prevDrawFbo, int prevReadFbo
    ) {
        renderAoOnlyOffscreen(spectrum, projMat, viewMat, sceneDepthTex, fullW, fullH, prevDrawFbo, prevReadFbo, false);
    }

    public void renderAoOnlyOffscreen(
        SkySpectrumController spectrum,
        Matrix4f projMat,
        Matrix4f viewMat,
        int sceneDepthTex,
        int fullW, int fullH,
        int prevDrawFbo, int prevReadFbo,
        boolean isEnd
    ) {
        readyThisFrame = false;
        ensureInit();
        if (spectrum.terrainFxMode != 0 || sceneDepthTex <= 0) return;
        if (!ensureHalfResFbos(fullW, fullH, prevDrawFbo, prevReadFbo)) return;

        invProj.set(projMat).invert();
        invView.set(viewMat).invert();

        RenderSystem.disableDepthTest();
        RenderSystem.disableBlend();

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepthTex);

        lightingShader.bind();
        lightingShader.setUniform1i("uSceneDepthTex", 1);
        lightingShader.setUniformMatrix4f("uProj", projMat);
        lightingShader.setUniform2f("uDepthLin", 2.0f * invProj.m23(), invProj.m33() - invProj.m23());
        lightingShader.setUniformMatrix4f("uInvProj", invProj);
        lightingShader.setUniformMatrix4f("uInvViewMat", invView);
        lightingShader.setUniform2f("uFullInvRes", 1.0f / Math.max(fullW, 1), 1.0f / Math.max(fullH, 1));
        lightingShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
        lightingShader.setUniform1f("uFogFar", Math.max(RenderSystem.getShaderFogEnd(), 48.0f));
        lightingShader.setUniform1i("uTerrainFxMode", isEnd ? 4 : 3); // 3=Nether cavern GTAO, 4=End vacuum GTAO

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        lightingShader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        bilateralShader.bind();
        bilateralShader.setUniform1i("uTerrainFxTex", 8);

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, blurFbo);
        GL11.glViewport(0, 0, fxW, fxH);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, fxTex);
        bilateralShader.setUniform2f("uBlurDir", 1.0f / fxW, 0.0f);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, blurTex);
        bilateralShader.setUniform2f("uBlurDir", 0.0f, 1.0f / fxH);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        bilateralShader.unbind();

        readyThisFrame = true;
    }

    public void compositeOntoTerrain() {
        if (!readyThisFrame || fxTex == 0) return;

        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_GREATER);
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
            GlStateManager.SrcFactor.DST_COLOR, GlStateManager.DstFactor.ZERO,
            GlStateManager.SrcFactor.ZERO, GlStateManager.DstFactor.ONE
        );

        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, fxTex);

        compositeShader.bind();
        compositeShader.setUniform1i("uTerrainFxTex", 8);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        compositeShader.unbind();

        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
    }

    public int getCloudShadowTex()   { return shadowTex; }
    public int getTerrainShadowTex() { return terrainShadowTex; }
    public float getShadowCenterX()  { return lastShadowCenterX; }
    public float getShadowCenterZ()  { return lastShadowCenterZ; }
    public float getShadowSpan()     { return SHADOW_SPAN; }
    public float getShadowRefY()     { return lastShadowRefY; }

    public int getHeightmapTex()     { return heightmapTex; }
    public float getHeightCenterX()  { return Float.isNaN(hmCenterX) ? 0.0f : hmCenterX; }
    public float getHeightCenterZ()  { return Float.isNaN(hmCenterZ) ? 0.0f : hmCenterZ; }
    public float getHeightSpan()     { return HM_SPAN; }
}