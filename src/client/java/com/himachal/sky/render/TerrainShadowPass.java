package com.himachal.sky.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.block.BlockState;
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
 * Phase 1 Himachal Deferred Terrain Pass:
 * 1. Texel-snapped 256x256 R8 Slanted Cloud Shadow Map (<0.15ms, skipped at night)
 * 2. Cached 128x128 RG16F Client Chunk Heightmap (R = outdoor surfaceY, G = torch/block light 0..1)
 * 3. Half-Res Cloud Shadows + Nighttime Moonlit Grading + Analytical GTAO + SSSS + Bilateral Denoise
 * 4. Hardware Early-Z multiplicative composite onto terrain pixels only (GL_GREATER at z=1.0)
 */
public class TerrainShadowPass {
    private static final int SHADOW_RES = 256;
    private static final float SHADOW_SPAN = 3200.0f;
    private static final float SHADOW_TEXEL = SHADOW_SPAN / SHADOW_RES;

    private static final int HM_RES = 128;
    private static final float HM_STEP = 2.0f; // 256x256 block coverage around camera
    private static final float HM_SPAN = HM_RES * HM_STEP;

    private SkyShaderProgram bakeShader;
    private SkyShaderProgram lightingShader;
    private SkyShaderProgram bilateralShader;
    private SkyShaderProgram compositeShader;

    private int shadowFbo = 0;
    private int shadowTex = 0;

    private int fxFbo = 0;
    private int fxTex = 0;
    private int blurFbo = 0;
    private int blurTex = 0;
    private int fxW = 0;
    private int fxH = 0;

    private int heightmapTex = 0;
    private FloatBuffer heightmapBuf = null;
    private ClientWorld lastHmWorld = null;
    private float hmCenterX = Float.NaN;
    private float hmCenterZ = Float.NaN;
    private long lastHmUpdateNanos = 0L;
    private final BlockPos.Mutable mutablePos = new BlockPos.Mutable();

    private final Matrix4f invProj = new Matrix4f();
    private final Matrix4f invView = new Matrix4f();
    private final Matrix4f fullInvViewProj = new Matrix4f();
    private final Vector3f viewSunDir = new Vector3f();

    private boolean readyThisFrame = false;
    private float lastShadowCenterX = 0.0f;
    private float lastShadowCenterZ = 0.0f;
    private float lastShadowRefY = 192.0f;

    public void ensureInit() {
        if (bakeShader != null) return;
        bakeShader      = new SkyShaderProgram("/assets/himachalsky/shaders/fullscreen_quad.vsh", "/assets/himachalsky/shaders/cloud_shadow_bake.fsh");
        lightingShader  = new SkyShaderProgram("/assets/himachalsky/shaders/fullscreen_quad.vsh", "/assets/himachalsky/shaders/terrain_lighting.fsh");
        bilateralShader = new SkyShaderProgram("/assets/himachalsky/shaders/fullscreen_quad.vsh", "/assets/himachalsky/shaders/terrain_bilateral.fsh");
        compositeShader = new SkyShaderProgram("/assets/himachalsky/shaders/fullscreen_quad.vsh", "/assets/himachalsky/shaders/terrain_composite.fsh");

        shadowTex = GL11.glGenTextures();
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, SHADOW_RES, SHADOW_RES, 0, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        shadowFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, shadowTex, 0);
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);

        // 128x128 RG16F: R = Outdoor Surface Y (MOTION_BLOCKING), G = Surface Block-Light (0..1)
        heightmapBuf = MemoryUtil.memAllocFloat(HM_RES * HM_RES * 2);
        heightmapTex = GL11.glGenTextures();
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RG16F, HM_RES, HM_RES, 0, GL30.GL_RG, GL11.GL_FLOAT, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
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
        int id = GL11.glGenTextures();
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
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

    public void updateHeightmapIfNeeded(ClientWorld world, float camX, float camZ) {
        if (world == null) return;
        long now = System.nanoTime();
        float snapX = (float) Math.floor(camX / HM_STEP) * HM_STEP;
        float snapZ = (float) Math.floor(camZ / HM_STEP) * HM_STEP;
        boolean worldChanged = (world != lastHmWorld);
        if (!worldChanged && !Float.isNaN(hmCenterX)) {
            float dx = snapX - hmCenterX;
            float dz = snapZ - hmCenterZ;
            boolean timedOut = (now - lastHmUpdateNanos) > 1_200_000_000L; // Refresh every 1.2s for placed torches
            if (!timedOut && (dx * dx + dz * dz < 64.0f)) return;
        }

        lastHmWorld = world;
        hmCenterX = snapX;
        hmCenterZ = snapZ;
        lastHmUpdateNanos = now;

        heightmapBuf.clear();
        float half = HM_SPAN * 0.5f;
        int cachedCx = Integer.MIN_VALUE;
        int cachedCz = Integer.MIN_VALUE;
        WorldChunk cachedChunk = null;

        for (int iz = 0; iz < HM_RES; iz++) {
            int wz = (int) Math.floor(snapZ - half + (iz + 0.5f) * HM_STEP);
            int cz = wz >> 4;
            int lz = wz & 15;
            for (int ix = 0; ix < HM_RES; ix++) {
                int wx = (int) Math.floor(snapX - half + (ix + 0.5f) * HM_STEP);
                int cx = wx >> 4;
                if (cx != cachedCx || cz != cachedCz) {
                    cachedCx = cx;
                    cachedCz = cz;
                    cachedChunk = world.isChunkLoaded(cx, cz) ? world.getChunk(cx, cz) : null;
                }
                                if (cachedChunk != null) {
                    int bottomY = world.getBottomY();
                    int y = cachedChunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING, wx & 15, lz);
                    // Step down past tree canopies & trunks so birch trunks/under-tree grass stay outdoors
                    for (int step = 0; step < 48 && y > bottomY; step++) {
                        mutablePos.set(wx, y, wz);
                        BlockState bs = cachedChunk.getBlockState(mutablePos);
                        if (bs.isAir() || bs.isIn(BlockTags.LEAVES) || bs.isIn(BlockTags.LOGS) || !bs.getFluidState().isEmpty() || !bs.isOpaque()) {
                            y--;
                        } else {
                            break;
                        }
                    }
                    int solidTopY = y + 1;
                    mutablePos.set(wx, solidTopY, wz);
                    int bl = world.getLightLevel(LightType.BLOCK, mutablePos);
                    heightmapBuf.put((float) solidTopY);
                    heightmapBuf.put(bl / 15.0f);
                } else {
                    heightmapBuf.put(-1000.0f);
                    heightmapBuf.put(0.0f);
                }
            }
        }
        heightmapBuf.flip();

        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
        int pRow = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        int pSkipR = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int pSkipP = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        int pAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        int pPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (pPbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        try {
            GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, HM_RES, HM_RES, GL30.GL_RG, GL11.GL_FLOAT, heightmapBuf);
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, pRow);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, pSkipR);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, pSkipP);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, pAlign);
            if (pPbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pPbo);
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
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
        updateHeightmapIfNeeded(world, camX, camZ);
        if (spectrum.terrainFxMode == 2 || sceneDepthTex <= 0) return;

        if (!ensureHalfResFbos(fullW, fullH, prevDrawFbo, prevReadFbo)) return;

        float shadowCenterX = (float) Math.floor(camX / SHADOW_TEXEL) * SHADOW_TEXEL;
        float shadowCenterZ = (float) Math.floor(camZ / SHADOW_TEXEL) * SHADOW_TEXEL;
        float shadowRefY = (uniforms.cloudGenus == SkySpectrumController.GENUS_AUTO)
            ? uniforms.lowAlt
            : uniforms.cloudAltLow;
        lastShadowCenterX = shadowCenterX;
        lastShadowCenterZ = shadowCenterZ;
        lastShadowRefY = shadowRefY;

        RenderSystem.disableDepthTest();
        RenderSystem.disableBlend();

        if (uniforms.sunDir.y > 0.005f) {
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
        }

        invProj.set(projMat).invert();
        invView.set(viewMat).invert();
        fullInvViewProj.set(projMat).mul(viewMat).invert();
        viewMat.transformDirection(uniforms.sunDir, viewSunDir).normalize();

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepthTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);

        lightingShader.bind();
        lightingShader.setUniform1i("uSceneDepthTex", 1);
        lightingShader.setUniform1i("uCloudShadowMap", 8);
        lightingShader.setUniform1i("uWorldHeightmap", 9);

        lightingShader.setUniformMatrix4f("uProj", projMat);
        float m32 = projMat.m32();
        float invM32 = (Math.abs(m32) > 1e-6f) ? (1.0f / m32) : -1.0f;
        lightingShader.setUniform2f("uDepthLin", 2.0f * invM32, (projMat.m22() - 1.0f) * invM32);
        lightingShader.setUniformMatrix4f("uInvProj", invProj);
        lightingShader.setUniformMatrix4f("uInvViewMat", invView);
        lightingShader.setUniformMatrix4f("uFullInvViewProj", fullInvViewProj);

        lightingShader.setUniform3f("uCamPos", camX, camY, camZ);
        lightingShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
        lightingShader.setUniform3f("uViewSunDir", viewSunDir.x, viewSunDir.y, viewSunDir.z);
        lightingShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
        lightingShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
        lightingShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
        lightingShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
        lightingShader.setUniform3f("uCloudSeed", uniforms.cloudSeedX, uniforms.cloudSeedZ, uniforms.cloudSeedHash);
        lightingShader.setUniform1f("uNightFactor", uniforms.nightFactor);
        lightingShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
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

    public int getCloudShadowTex()  { return shadowTex; }
    public float getShadowCenterX() { return lastShadowCenterX; }
    public float getShadowCenterZ() { return lastShadowCenterZ; }
    public float getShadowSpan()    { return SHADOW_SPAN; }
    public float getShadowRefY()    { return lastShadowRefY; }

    public int getHeightmapTex()    { return heightmapTex; }
    public float getHeightCenterX() { return Float.isNaN(hmCenterX) ? 0.0f : hmCenterX; }
    public float getHeightCenterZ() { return Float.isNaN(hmCenterZ) ? 0.0f : hmCenterZ; }
    public float getHeightSpan()    { return HM_SPAN; }
}
