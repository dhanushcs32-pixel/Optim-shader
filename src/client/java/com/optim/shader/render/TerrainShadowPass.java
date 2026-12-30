package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

/**
 * Deferred Terrain Shadow & Relief Pass (backed by shared toroidal WorldSurfaceMap):
 * 1. Texel-snapped 256x256 R8 Slanted Cloud Shadow Map
 * 2. Event-driven 320x320 toroidal RGBA16F World-Space Terrain Shadow Horizon Map
 * 3. Half-Res Unified Direct-Sun Relief + Analytical GTAO + Clip-Space SSSS + Bilateral Denoise
 */
public class TerrainShadowPass {
    private static final int SHADOW_RES = 256;
    private static final float SHADOW_SPAN = 3200.0f;
    private static final float SHADOW_TEXEL = SHADOW_SPAN / SHADOW_RES;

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

    private int lastTerrBakeHmRev = -1;
    private boolean lastTerrUnderwater = false;
    private boolean terrShadowClearedInDeadZone = false;
    private float lastTerrSunX = Float.NaN, lastTerrSunY = Float.NaN, lastTerrSunZ = Float.NaN;
    private boolean cloudShadowClearedAtNight = false;
    private long lastCloudBakeNanos = 0L;
    private float lastCloudBakeCx = Float.NaN, lastCloudBakeCz = Float.NaN;
    private float lastCloudBakeSunX = Float.NaN, lastCloudBakeSunY = Float.NaN, lastCloudBakeSunZ = Float.NaN;
    private int lastCloudBakeSpecRev = -1;
    private boolean fxOffCleared = false;
    private static final float[] CLEAR_WHITE = { 1.0f, 1.0f, 1.0f, 1.0f };
    private static final float[] CLEAR_TERR  = { -1000.0f, 1.0f, -1000.0f, 1.0f };

    private final Vector3f viewSunDir = new Vector3f();
    private boolean readyThisFrame = false;
    private int lastFxDimMode = 0;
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

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        try {
            shadowTex = GlUtils.createTex2D(GL30.GL_R8, GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, SHADOW_RES, SHADOW_RES, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
            shadowFbo = GlUtils.createColorFbo(shadowTex);

            terrainShadowTex = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_FLOAT, WorldSurfaceMap.RES, WorldSurfaceMap.RES, GL11.GL_LINEAR, GL11.GL_REPEAT);
            terrainShadowFbo = GlUtils.createColorFbo(terrainShadowTex);
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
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

        fxTex = GlUtils.createTex2D(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        fxFbo = GlUtils.createColorFbo(fxTex);
        blurTex = GlUtils.createTex2D(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        blurFbo = GlUtils.createColorFbo(blurTex);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        if (fxFbo == 0 || blurFbo == 0) {
            if (fxTex != 0)   { GL11.glDeleteTextures(fxTex); fxTex = 0; }
            if (fxFbo != 0)   { GL30.glDeleteFramebuffers(fxFbo); fxFbo = 0; }
            if (blurTex != 0) { GL11.glDeleteTextures(blurTex); blurTex = 0; }
            if (blurFbo != 0) { GL30.glDeleteFramebuffers(blurFbo); blurFbo = 0; }
            fxW = 0; fxH = 0;
            return false;
        }
        fxW = targetW;
        fxH = targetH;
        return true;
    }

    public void renderOffscreen(
        FrameContext fc,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        WorldSurfaceMap surfaceMap,
        int sceneDepthTex
    ) {
        readyThisFrame = false;
        ensureInit();
        int fullW = fc.viewport[2], fullH = fc.viewport[3];
        if (spectrum.terrainFxMode == 2 || sceneDepthTex <= 0) {
            if (spectrum.terrainFxMode == 2 && !fxOffCleared && shadowFbo != 0 && terrainShadowFbo != 0) {
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
                GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_WHITE);
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, terrainShadowFbo);
                GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_TERR);
                fc.restoreFboAndViewport();
                fxOffCleared = true;
                lastCloudBakeNanos = 0L;
                lastTerrBakeHmRev = -1;
                terrShadowClearedInDeadZone = false;
            }
            return;
        }
        fxOffCleared = false;
        if (!ensureHalfResFbos(fullW, fullH, fc.prevDrawFbo, fc.prevReadFbo)) return;

        float shadowCenterX = (float) Math.floor(fc.camX / SHADOW_TEXEL) * SHADOW_TEXEL;
        float shadowCenterZ = (float) Math.floor(fc.camZ / SHADOW_TEXEL) * SHADOW_TEXEL;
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
        GpuPassProfiler.begin(GpuPassProfiler.Pass.SHADOW_GTAO);
        try {

        net.minecraft.client.MinecraftClient mcTs = net.minecraft.client.MinecraftClient.getInstance();
        boolean paused = (mcTs != null && mcTs.isPaused());
        long nowN = System.nanoTime();
        boolean windTickDue = !paused && (uniforms.cloudWindSpeed > 0.01f || uniforms.frontStrength > 0.01f)
            && ((nowN - lastCloudBakeNanos) >= 50_000_000L);
        boolean cloudBakeDirty = (lastCloudBakeNanos == 0L)
            || windTickDue
            || Float.isNaN(lastCloudBakeCx)
            || Math.abs(shadowCenterX - lastCloudBakeCx) > 0.5f
            || Math.abs(shadowCenterZ - lastCloudBakeCz) > 0.5f
            || Math.abs(uniforms.sunDir.x - lastCloudBakeSunX) > 0.0004f
            || Math.abs(uniforms.sunDir.y - lastCloudBakeSunY) > 0.0004f
            || Math.abs(uniforms.sunDir.z - lastCloudBakeSunZ) > 0.0004f
            || (spectrum.spectrumRevision != lastCloudBakeSpecRev);
        boolean sunUp = (uniforms.sunDir.y > 0.01f);
        if (sunUp && cloudBakeDirty) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL11.glViewport(0, 0, SHADOW_RES, SHADOW_RES);
            bakeShader.bind();
            bakeShader.setUniform1i("uCloudWeatherMap", 0);
            bakeShader.setUniform1i("uCumulusHero3D", 3);
            bakeShader.setUniform1i("uMidClouds2D", 4);
            bakeShader.setUniform1i("uStormHero3D", 6);
            bakeShader.setUniform1i("uOvercastHero3D", 7);
            uniforms.upload(bakeShader, fc.camX, fc.camY, fc.camZ);
            bakeShader.setUniform2f("uShadowCenterXZ", shadowCenterX, shadowCenterZ);
            bakeShader.setUniform1f("uShadowSpan", SHADOW_SPAN);
            bakeShader.setUniform1f("uShadowRefY", shadowRefY);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            bakeShader.unbind();
            lastCloudBakeNanos = nowN;
            lastCloudBakeCx = shadowCenterX;
            lastCloudBakeCz = shadowCenterZ;
            lastCloudBakeSunX = uniforms.sunDir.x;
            lastCloudBakeSunY = uniforms.sunDir.y;
            lastCloudBakeSunZ = uniforms.sunDir.z;
            lastCloudBakeSpecRev = spectrum.spectrumRevision;
            cloudShadowClearedAtNight = false;
        } else if (!sunUp && !cloudShadowClearedAtNight) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, shadowFbo);
            GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_WHITE);
            lastCloudBakeNanos = 0L;
            cloudShadowClearedAtNight = true;
        }
        boolean sunInDeadZone = (uniforms.sunDir.y <= 0.015f && uniforms.sunDir.y >= -0.04f);
        boolean isUnderwater = (fc.camera != null && fc.camera.getSubmersionType() == net.minecraft.block.enums.CameraSubmersionType.WATER);
        boolean sunMoved = Float.isNaN(lastTerrSunX)
            || Math.abs(uniforms.sunDir.x - lastTerrSunX) > 0.00005f
            || Math.abs(uniforms.sunDir.y - lastTerrSunY) > 0.00005f
            || ((uniforms.sunDir.y > 0.015f) != (lastTerrSunY > 0.015f))
            || ((uniforms.sunDir.y < -0.04f) != (lastTerrSunY < -0.04f))
            || Math.abs(uniforms.sunDir.z - lastTerrSunZ) > 0.00005f;
        boolean needTerrShadowBake = (spectrum.terrainFxMode == 0) || (spectrum.waterMode != 2);
        int hmRev = surfaceMap.getRevision();
        if (needTerrShadowBake && Math.max(uniforms.stormDarken, uniforms.rainMorph) <= 0.88f) {
            if (sunInDeadZone) {
                if (!terrShadowClearedInDeadZone) {
                    GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, terrainShadowFbo);
                    GL30.glClearBufferfv(GL11.GL_COLOR, 0, CLEAR_TERR);
                    terrShadowClearedInDeadZone = true;
                    lastTerrBakeHmRev = -1;
                }
            } else if (terrShadowClearedInDeadZone || hmRev != lastTerrBakeHmRev || sunMoved || isUnderwater != lastTerrUnderwater) {
                terrShadowClearedInDeadZone = false;
                lastTerrBakeHmRev = hmRev;
                lastTerrUnderwater = isUnderwater;
                lastTerrSunX = uniforms.sunDir.x;
                lastTerrSunY = uniforms.sunDir.y;
                lastTerrSunZ = uniforms.sunDir.z;

                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, terrainShadowFbo);
                GL11.glViewport(0, 0, WorldSurfaceMap.RES, WorldSurfaceMap.RES);
                GL13.glActiveTexture(GL13.GL_TEXTURE9);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, surfaceMap.getHeightmapTex());

                terrainShadowBakeShader.bind();
                terrainShadowBakeShader.setUniform1i("uWorldHeightmap", 9);
                terrainShadowBakeShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
                terrainShadowBakeShader.setUniform2i("uOriginTexel", surfaceMap.getOriginTexX(), surfaceMap.getOriginTexZ());
                terrainShadowBakeShader.setUniform1f("uMaxHeightY", surfaceMap.getMaxOccY() + 2.5f);
                terrainShadowBakeShader.setUniform1f("uWaterDepthMargin", isUnderwater ? 48.0f : 0.0f);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                terrainShadowBakeShader.unbind();
            }
        }

        fc.viewMat.transformDirection(uniforms.sunDir, viewSunDir).normalize();

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepthTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, shadowTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, surfaceMap.getHeightmapTex());
        GL13.glActiveTexture(GL13.GL_TEXTURE10); GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowTex);

        lightingShader.bind();
        lightingShader.setUniform1i("uSceneDepthTex", 1);
        lightingShader.setUniform1i("uCloudShadowMap", 8);
        lightingShader.setUniform1i("uWorldHeightmap", 9);
        lightingShader.setUniform1i("uTerrainShadowMap", 10);

        lightingShader.setUniformMatrix4f("uProj", fc.projMat);
        lightingShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
        lightingShader.setUniformMatrix4f("uInvProj", fc.invProj);
        lightingShader.setUniformMatrix4f("uInvViewMat", fc.invView);

        lightingShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
        lightingShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
        lightingShader.setUniform3f("uViewSunDir", viewSunDir.x, viewSunDir.y, viewSunDir.z);
        lightingShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
        lightingShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
        lightingShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
        lightingShader.setUniform1f("uNightFactor", uniforms.nightFactor);
        lightingShader.setUniform1f("uStormDarken", uniforms.stormDarken);
        lightingShader.setUniform1f("uRainMorph", uniforms.rainMorph);

        lightingShader.setUniform2f("uShadowCenterXZ", shadowCenterX, shadowCenterZ);
        lightingShader.setUniform1f("uShadowSpan", SHADOW_SPAN);
        lightingShader.setUniform1f("uShadowRefY", shadowRefY);
        lightingShader.setUniform2f("uHeightCenterXZ", surfaceMap.getCenterX(), surfaceMap.getCenterZ());
        lightingShader.setUniform1f("uHeightSpan", surfaceMap.getSpan());
        lightingShader.setUniform2f("uHeightOriginUv", surfaceMap.getOriginUvX(), surfaceMap.getOriginUvZ());
        lightingShader.setUniform2f("uFullInvRes", 1.0f / Math.max(fullW, 1), 1.0f / Math.max(fullH, 1));
        lightingShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
        lightingShader.setUniform1f("uFogFar", Math.max(RenderSystem.getShaderFogEnd(), 4.0f));
        lightingShader.setUniform1i("uTerrainFxMode", spectrum.terrainFxMode);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        lightingShader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE10); GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        if (spectrum.terrainFxMode == 0) {
            runBilateralDenoise();
        }
        } finally {
            GpuPassProfiler.end();
        }
        lastFxDimMode = 0;
        readyThisFrame = true;
    }

    public void renderAoOnlyOffscreen(FrameContext fc, SkySpectrumController spectrum, int sceneDepthTex, boolean isEnd) {
        readyThisFrame = false;
        ensureInit();
        int fullW = fc.viewport[2], fullH = fc.viewport[3];
        if (spectrum.terrainFxMode != 0 || sceneDepthTex <= 0) return;
        if (!ensureHalfResFbos(fullW, fullH, fc.prevDrawFbo, fc.prevReadFbo)) return;

        RenderSystem.disableDepthTest();
        RenderSystem.disableBlend();
        GpuPassProfiler.begin(GpuPassProfiler.Pass.SHADOW_GTAO);
        try {

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fxFbo);
        GL11.glViewport(0, 0, fxW, fxH);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneDepthTex);

        lightingShader.bind();
        lightingShader.setUniform1i("uSceneDepthTex", 1);
        lightingShader.setUniformMatrix4f("uProj", fc.projMat);
        lightingShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
        lightingShader.setUniformMatrix4f("uInvProj", fc.invProj);
        lightingShader.setUniformMatrix4f("uInvViewMat", fc.invView);
        lightingShader.setUniform2f("uFullInvRes", 1.0f / Math.max(fullW, 1), 1.0f / Math.max(fullH, 1));
        lightingShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
        lightingShader.setUniform1f("uFogFar", Math.max(RenderSystem.getShaderFogEnd(), 4.0f));
        lightingShader.setUniform1i("uTerrainFxMode", isEnd ? 4 : 3);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        lightingShader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        runBilateralDenoise();
        } finally {
            GpuPassProfiler.end();
        }
        lastFxDimMode = isEnd ? 4 : 3;
        readyThisFrame = true;
    }

    public void renderNetherOffscreen(FrameContext fc, SkySpectrumController spectrum, int sceneDepthTex) {
        renderAoOnlyOffscreen(fc, spectrum, sceneDepthTex, false);
    }

    private void runBilateralDenoise() {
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

        float aoStr   = (lastFxDimMode == 3) ? 0.34f : ((lastFxDimMode == 4) ? 0.28f : 1.00f);
        float aoFloor = (lastFxDimMode == 3) ? 0.74f : ((lastFxDimMode == 4) ? 0.82f : 0.56f);
        compositeShader.bind();
        compositeShader.setUniform1i("uTerrainFxTex", 8);
        compositeShader.setUniform1f("uAoStrength", aoStr);
        compositeShader.setUniform1f("uAoFloor", aoFloor);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        compositeShader.unbind();

        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
    }

    public boolean isReadyThisFrame() { return readyThisFrame && fxTex != 0; }
    public int getTerrainFxTex() { return fxTex; }
    public float getAoStrength() { return (lastFxDimMode == 3) ? 0.34f : ((lastFxDimMode == 4) ? 0.28f : 1.00f); }
    public float getAoFloor() { return (lastFxDimMode == 3) ? 0.74f : ((lastFxDimMode == 4) ? 0.82f : 0.56f); }
    public int getCloudShadowTex() { return shadowTex; }
    public int getTerrainShadowTex() { return terrainShadowTex; }
    public float getShadowCenterX()  { return lastShadowCenterX; }
    public float getShadowCenterZ()  { return lastShadowCenterZ; }
    public float getShadowSpan()     { return SHADOW_SPAN; }
    public float getShadowRefY()     { return lastShadowRefY; }

    public void destroy() {
        if (bakeShader != null) { bakeShader.destroy(); bakeShader = null; }
        if (terrainShadowBakeShader != null) { terrainShadowBakeShader.destroy(); terrainShadowBakeShader = null; }
        if (lightingShader != null) { lightingShader.destroy(); lightingShader = null; }
        if (bilateralShader != null) { bilateralShader.destroy(); bilateralShader = null; }
        if (compositeShader != null) { compositeShader.destroy(); compositeShader = null; }
        if (shadowFbo != 0) { GL30.glDeleteFramebuffers(shadowFbo); shadowFbo = 0; }
        if (shadowTex != 0) { GL11.glDeleteTextures(shadowTex); shadowTex = 0; }
        if (terrainShadowFbo != 0) { GL30.glDeleteFramebuffers(terrainShadowFbo); terrainShadowFbo = 0; }
        if (terrainShadowTex != 0) { GL11.glDeleteTextures(terrainShadowTex); terrainShadowTex = 0; }
        if (fxFbo != 0) { GL30.glDeleteFramebuffers(fxFbo); fxFbo = 0; }
        if (fxTex != 0) { GL11.glDeleteTextures(fxTex); fxTex = 0; }
        if (blurFbo != 0) { GL30.glDeleteFramebuffers(blurFbo); blurFbo = 0; }
        if (blurTex != 0) { GL11.glDeleteTextures(blurTex); blurTex = 0; }
    }
}