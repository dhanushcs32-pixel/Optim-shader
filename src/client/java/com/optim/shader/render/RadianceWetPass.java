package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

/**
 * Phase 3 Optim Temporal Radiance Cascades (SSGI) + Rain-Slick Wet Terrain:
 * 1. Half-res RGBA16F temporal indirect light bounce (reprojected via prevViewProj)
 * 2. Separable 5x5 depth-aware bilateral spatial denoise
 * 3. Full-res Early-Z (GL_GREATER at z=1.0) linear composite with wet puddles & SSR
 */
public class RadianceWetPass {
    private SkyShaderProgram cascadeShader;
    private SkyShaderProgram bilateralShader;
    private SkyShaderProgram compositeShader;

    private final int[] giHistFbo = new int[2];
    private final int[] giHistTex = new int[2];
    private int giBlurFbo = 0;
    private int giBlurTex = 0;
    private int giFinalFbo = 0;
    private int giFinalTex = 0;
    private int giW = 0;
    private int giH = 0;

    private int pingIdx = 0;
    private int frameIndex = 0;
    private boolean hasPrevFrame = false;
    private boolean compositedLastFrame = false;
    private ClientWorld lastWorld = null;

    public boolean didCompositeLastFrame() { return compositedLastFrame; }

    private final Matrix4f invProj = new Matrix4f();
    private final Matrix4f invView = new Matrix4f();
    private final Matrix4f prevViewProj = new Matrix4f();
    private final Vector3f prevCamPos = new Vector3f();
    private final float[] pointLightViewPos = new float[OptimPostPass.MAX_POINT_LIGHTS * 4];
    private final org.joml.Vector4f tmpLightV4 = new org.joml.Vector4f();
    private final int[] viewport = new int[4];
    private final int[] savedTex2D = new int[3];

    public void ensureInit() {
        if (cascadeShader != null) return;
        cascadeShader   = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/radiance_cascades.fsh");
        bilateralShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_bilateral.fsh");
        compositeShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/radiance_composite.fsh");
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
    }

    private static int createRgba16fTex(int w, int h) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int id = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, w, h, 0, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null);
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

    private boolean ensureHalfResFbos(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        int targetW = Math.max(64, fullW / 2);
        int targetH = Math.max(64, fullH / 2);
        if (giHistFbo[0] != 0 && giFinalFbo != 0 && giW == targetW && giH == targetH) {
            return true;
        }

        for (int i = 0; i < 2; i++) {
            if (giHistTex[i] != 0) { GL11.glDeleteTextures(giHistTex[i]); giHistTex[i] = 0; }
            if (giHistFbo[i] != 0) { GL30.glDeleteFramebuffers(giHistFbo[i]); giHistFbo[i] = 0; }
        }
        if (giBlurTex != 0)  { GL11.glDeleteTextures(giBlurTex); giBlurTex = 0; }
        if (giBlurFbo != 0)  { GL30.glDeleteFramebuffers(giBlurFbo); giBlurFbo = 0; }
        if (giFinalTex != 0) { GL11.glDeleteTextures(giFinalTex); giFinalTex = 0; }
        if (giFinalFbo != 0) { GL30.glDeleteFramebuffers(giFinalFbo); giFinalFbo = 0; }

        for (int i = 0; i < 2; i++) {
            giHistTex[i] = createRgba16fTex(targetW, targetH);
            giHistFbo[i] = createFbo(giHistTex[i]);
        }
        giBlurTex  = createRgba16fTex(targetW, targetH);
        giBlurFbo  = createFbo(giBlurTex);
        giFinalTex = createRgba16fTex(targetW, targetH);
        giFinalFbo = createFbo(giFinalTex);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);

        if (giHistFbo[0] == 0 || giHistFbo[1] == 0 || giBlurFbo == 0 || giFinalFbo == 0) {
            return false;
        }
        giW = targetW;
        giH = targetH;
        hasPrevFrame = false;
        return true;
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

    public void renderAfterEntities(
        ClientWorld world,
        Camera camera,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        TerrainShadowPass terrainShadowPass,
        OptimWaterPass optimWaterPass,
        CloudTextures cloudTextures,
        CloudMap2D midCloudsMap,
        CloudMap2D highCloudsMap,
        Matrix4f projMat,
        Matrix4f viewMat,
        float elapsedSec,
        int cloudBufferTex,
        float minCloudY
    ) {
        compositedLastFrame = false;
        if (world != lastWorld) {
            lastWorld = world;
            hasPrevFrame = false;
        }
        if (!optimWaterPass.hasOpaqueSnapshot()) return;
        if (camera.getSubmersionType() != CameraSubmersionType.NONE) { hasPrevFrame = false; return; }

        boolean isNether    = (world != null && world.getRegistryKey() == net.minecraft.world.World.NETHER);
        boolean isEnd       = (world != null && world.getRegistryKey() == net.minecraft.world.World.END);
        boolean isOverworld = (!isNether && !isEnd);
        boolean doGi        = (spectrum.giMode != 0);
        boolean doWet       = (isOverworld && uniforms.terrainWetness > 0.015f);
        boolean doNight     = (isOverworld && uniforms.manualSpectrum > 0.01f && Math.max(uniforms.nightFactor, uniforms.twilightDark) > 0.01f);
        boolean doHaze      = (isNether || isEnd || uniforms.hazeDensity > 0.005f);
        boolean doSheen     = (isOverworld && Math.max(uniforms.sunsetFactor, uniforms.duskFactor) > 0.02f && uniforms.nightFactor < 0.90f);
        boolean doCloud     = (isOverworld && cloudBufferTex > 0 && minCloudY < 500.0f);
        boolean doLights    = (OptimPostPass.activePointLightCount > 0);
        if (!doGi && !doWet && !doNight && !doHaze && !doSheen && !doCloud && !doLights) {
            hasPrevFrame = false;
            return;
        }

        ensureInit();
        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        int fullW = viewport[2];
        int fullH = viewport[3];
        if (fullW != optimWaterPass.getSnapW() || fullH != optimWaterPass.getSnapH()) return;

        if (doGi && !ensureHalfResFbos(fullW, fullH, prevDrawFbo, prevReadFbo)) {
            doGi = false;
            if (!doWet && !doNight && !doHaze && !doSheen && !doCloud && !doLights) return;
        }

        Vec3d cam = camera.getPos();
        float camX = (float) cam.x;
        float camY = (float) cam.y;
        float camZ = (float) cam.z;

        invProj.set(projMat).invert();
        invView.set(viewMat).invert();
        float depthLinA = 2.0f * invProj.m23();
        float depthLinB = invProj.m33() - invProj.m23();

        saveMcTextureUnits();
        try {
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.disableBlend();

            int opaqueColor = optimWaterPass.getOpaqueColorTex();
            int opaqueDepth = optimWaterPass.getOpaqueDepthTex();

            if (doGi) {
                int writeIdx = pingIdx;
                int readIdx = 1 - pingIdx;

                RenderSystem.disableDepthTest();

                // Pass R1: Half-res Temporal Radiance Cascades (4 golden-angle 2-scale rays + reprojection)
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, giHistFbo[writeIdx]);
                GL11.glViewport(0, 0, giW, giH);

                GL13.glActiveTexture(GL13.GL_TEXTURE1);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColor);
                GL13.glActiveTexture(GL13.GL_TEXTURE2);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
                GL13.glActiveTexture(GL13.GL_TEXTURE6);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, giHistTex[readIdx]);
                GL13.glActiveTexture(GL13.GL_TEXTURE9);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getHeightmapTex());

                cascadeShader.bind();
                cascadeShader.setUniform1i("uOpaqueColorTex", 1);
                cascadeShader.setUniform1i("uOpaqueDepthTex", 2);
                cascadeShader.setUniform1i("uPrevGiTex", 6);
                cascadeShader.setUniform1i("uWorldHeightmap", 9);

                cascadeShader.setUniformMatrix4f("uProj", projMat);
                cascadeShader.setUniform2f("uDepthLin", depthLinA, depthLinB);
                cascadeShader.setUniformMatrix4f("uInvProj", invProj);
                cascadeShader.setUniformMatrix4f("uInvViewMat", invView);
                cascadeShader.setUniformMatrix4f("uPrevViewProj", prevViewProj);

                cascadeShader.setUniform3f("uCamPos", camX, camY, camZ);
                cascadeShader.setUniform3f("uPrevCamPos", prevCamPos.x, prevCamPos.y, prevCamPos.z);
                cascadeShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
                cascadeShader.setUniform3f("uSkyZenith", uniforms.skyZenith.x, uniforms.skyZenith.y, uniforms.skyZenith.z);
                cascadeShader.setUniform3f("uSkyHorizon", uniforms.skyHorizon.x, uniforms.skyHorizon.y, uniforms.skyHorizon.z);
                cascadeShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
                cascadeShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
            cascadeShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
                cascadeShader.setUniform1f("uNightFactor", uniforms.nightFactor);
                cascadeShader.setUniform1f("uStormDarken", uniforms.stormDarken);

                cascadeShader.setUniform2f("uHeightCenterXZ", terrainShadowPass.getHeightCenterX(), terrainShadowPass.getHeightCenterZ());
                cascadeShader.setUniform1f("uHeightSpan", terrainShadowPass.getHeightSpan());
                cascadeShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
                cascadeShader.setUniform1i("uFrameIndex", frameIndex);
                cascadeShader.setUniform1i("uHasPrevFrame", hasPrevFrame ? 1 : 0);
                cascadeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
                cascadeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
                cascadeShader.setUniform3f("uNetherFogCol", spectrum.activeNetherFogColor.x, spectrum.activeNetherFogColor.y, spectrum.activeNetherFogColor.z);

                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                cascadeShader.unbind();

                // Pass R2: Separable 5x5 Depth-Aware Bilateral Denoise (keeps temporal history pristine!)
                bilateralShader.bind();
                bilateralShader.setUniform1i("uTerrainFxTex", 8);

                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, giBlurFbo);
                GL11.glViewport(0, 0, giW, giH);
                GL13.glActiveTexture(GL13.GL_TEXTURE8);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, giHistTex[writeIdx]);
                bilateralShader.setUniform2f("uBlurDir", 1.0f / giW, 0.0f);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, giFinalFbo);
                GL11.glViewport(0, 0, giW, giH);
                GL13.glActiveTexture(GL13.GL_TEXTURE8);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, giBlurTex);
                bilateralShader.setUniform2f("uBlurDir", 0.0f, 1.0f / giH);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                bilateralShader.unbind();

                pingIdx = 1 - pingIdx;
                frameIndex++;
                prevViewProj.set(projMat).mul(viewMat);
                prevCamPos.set(camX, camY, camZ);
                hasPrevFrame = true;
            } else { hasPrevFrame = false; }

            // Pass R3: Full-res Early-Z Linear Composite (Overworld/End skip sky via GL_GREATER; Nether shades void fog)
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL11.glViewport(viewport[0], viewport[1], fullW, fullH);

            if (isNether) {
                RenderSystem.disableDepthTest();
            } else {
                RenderSystem.enableDepthTest();
                RenderSystem.depthFunc(GL11.GL_GREATER);
            }

            cloudTextures.bindWeather(0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColor);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
            midCloudsMap.bind(4);
            highCloudsMap.bind(5);
            GL13.glActiveTexture(GL13.GL_TEXTURE6);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, doGi ? giFinalTex : 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE7);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, doCloud ? cloudBufferTex : 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getCloudShadowTex());
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getHeightmapTex());

            compositeShader.bind();
            compositeShader.setUniform1i("uCloudWeatherMap", 0);
            compositeShader.setUniform1i("uOpaqueColorTex", 1);
            compositeShader.setUniform1i("uOpaqueDepthTex", 2);
            compositeShader.setUniform1i("uMidClouds2D", 4);
            compositeShader.setUniform1i("uHighClouds2D", 5);
            compositeShader.setUniform1i("uGiTex", 6);
            compositeShader.setUniform1i("uCloudBuffer2D", 7);
            compositeShader.setUniform1i("uHasCloudBuffer", doCloud ? 1 : 0);
            compositeShader.setUniform1f("uMinCloudY", minCloudY);
            compositeShader.setUniform1i("uCloudShadowMap", 8);
            compositeShader.setUniform1i("uWorldHeightmap", 9);

            compositeShader.setUniformMatrix4f("uProj", projMat);
            compositeShader.setUniform2f("uDepthLin", depthLinA, depthLinB);
            compositeShader.setUniformMatrix4f("uInvProj", invProj);
            compositeShader.setUniformMatrix4f("uViewMat", viewMat);
            compositeShader.setUniformMatrix4f("uInvViewMat", invView);

            compositeShader.setUniform3f("uCamPos", camX, camY, camZ);
            compositeShader.setUniform1f("uTime", elapsedSec);
            compositeShader.setUniform3f("uCloudWind", uniforms.getWindOffsetX(), 0.0f, uniforms.getWindOffsetZ());
            compositeShader.setUniform3f("uCloudSeed", uniforms.cloudSeedX, uniforms.cloudSeedZ, uniforms.cloudSeedHash);
            compositeShader.setUniform3f("uSunDir", uniforms.sunDir.x, uniforms.sunDir.y, uniforms.sunDir.z);
            compositeShader.setUniform3f("uSunColor", uniforms.sunColor.x, uniforms.sunColor.y, uniforms.sunColor.z);
            compositeShader.setUniform3f("uSkyZenith", uniforms.skyZenith.x, uniforms.skyZenith.y, uniforms.skyZenith.z);
            compositeShader.setUniform3f("uSkyMid", uniforms.skyMid.x, uniforms.skyMid.y, uniforms.skyMid.z);
            compositeShader.setUniform3f("uSkyHorizon", uniforms.skyHorizon.x, uniforms.skyHorizon.y, uniforms.skyHorizon.z);
            compositeShader.setUniform3f("uSkyHorizonWarm", uniforms.skyHorizonWarm.x, uniforms.skyHorizonWarm.y, uniforms.skyHorizonWarm.z);

            compositeShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
            compositeShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
            compositeShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
            int plCount = Math.min(OptimPostPass.activePointLightCount, OptimPostPass.MAX_POINT_LIGHTS);
            compositeShader.setUniform1i("uPointLightCount", plCount);
            compositeShader.setUniform1i("uHandLightIdx", OptimPostPass.activeHandLightIdx);
            if (plCount > 0) {
                for (int li = 0; li < plCount; li++) {
                    int o = li * 4;
                    tmpLightV4.set(OptimPostPass.activePointLightPos[o], OptimPostPass.activePointLightPos[o + 1], OptimPostPass.activePointLightPos[o + 2], 1.0f);
                    viewMat.transform(tmpLightV4);
                    pointLightViewPos[o]     = tmpLightV4.x;
                    pointLightViewPos[o + 1] = tmpLightV4.y;
                    pointLightViewPos[o + 2] = tmpLightV4.z;
                    pointLightViewPos[o + 3] = OptimPostPass.activePointLightClearance[o >> 2];
                }
                compositeShader.setUniform4fv("uPointLightPos", OptimPostPass.activePointLightPos);
                compositeShader.setUniform4fv("uPointLightViewPos", pointLightViewPos);
                compositeShader.setUniform4fv("uPointLightCol", OptimPostPass.activePointLightCol);
            }
            float effHaze = (camera.getSubmersionType() == net.minecraft.block.enums.CameraSubmersionType.NONE) ? uniforms.hazeDensity : 0.0f;
            Vector3f sLin = uniforms.getSunLin();
            compositeShader.setUniform3f("uSunLin", sLin.x, sLin.y, sLin.z);
            uniforms.uploadHazeUniforms(compositeShader, camY, (lastWorld != null) ? (float) lastWorld.getSeaLevel() : 63.0f, effHaze);
            compositeShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
            compositeShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
            compositeShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            compositeShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            compositeShader.setUniform1f("uRainMorph", uniforms.rainMorph);
            compositeShader.setUniform1f("uTerrainWetness", uniforms.terrainWetness);
            compositeShader.setUniform1i("uGiEnabled", doGi ? 1 : 0);
            compositeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
            compositeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
            compositeShader.setUniform3f("uNetherFogCol", spectrum.activeNetherFogColor.x, spectrum.activeNetherFogColor.y, spectrum.activeNetherFogColor.z);
            compositeShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
            compositeShader.setUniform1f("uFogEnd", Math.max(RenderSystem.getShaderFogEnd(), 64.0f));

            compositeShader.setUniform2f("uHeightCenterXZ", terrainShadowPass.getHeightCenterX(), terrainShadowPass.getHeightCenterZ());
            compositeShader.setUniform1f("uHeightSpan", terrainShadowPass.getHeightSpan());
            compositeShader.setUniform2f("uShadowCenterXZ", terrainShadowPass.getShadowCenterX(), terrainShadowPass.getShadowCenterZ());
            compositeShader.setUniform1f("uShadowSpan", terrainShadowPass.getShadowSpan());
            compositeShader.setUniform1f("uShadowRefY", terrainShadowPass.getShadowRefY());

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            compositeShader.unbind();
            compositedLastFrame = true;
        } finally {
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
            restoreMcTextureUnits();

            RenderSystem.enableDepthTest();
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            RenderSystem.defaultBlendFunc();
            BufferRenderer.resetCurrentVertexBuffer();
            GlStateManager._glUseProgram(0);
        }
    }
}
