package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.world.ClientWorld;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

public class RadianceWetPass {
    private SkyShaderProgram cascadeShader;
    private SkyShaderProgram bilateralShader;
    private SkyShaderProgram pointLightShader;
    private SkyShaderProgram pointLightBlurShader;
    private SkyShaderProgram compositeShader;
    private final int[] giHistFbo = new int[2];
    private final int[] giHistTex = new int[2];
    private int giBlurFbo = 0;
    private int giBlurTex = 0;
    private int giFinalFbo = 0;
    private int giFinalTex = 0;
    private int giW = 0;
    private int giH = 0;
    private int plRawFbo = 0;
    private int plRawTex = 0;
    private int plBlurFbo = 0;
    private int plBlurTex = 0;
    private int plW = 0;
    private int plH = 0;

    private int pingIdx = 0;
    private int frameIndex = 0;
    private boolean hasPrevFrame = false;
    private boolean compositedLastFrame = false;
    private int lastSpectrumRev = -1;
    private ClientWorld lastWorld = null;

    private final Matrix4f prevViewProj = new Matrix4f();
    private final Vector3f prevCamPos = new Vector3f();
    private final float[] pointLightViewPos = new float[OptimPostPass.MAX_POINT_LIGHTS * 4];
    private final float[] lightBoundsArr = new float[4];
    private final Vector4f tmpLightV4 = new Vector4f();
    private final Vector4f tmpClipV4 = new Vector4f();

    public boolean didCompositeLastFrame() { return compositedLastFrame; }

    public void ensureInit() {
        if (cascadeShader != null) return;
        cascadeShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/radiance_cascades.fsh");
        bilateralShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/terrain_bilateral.fsh");
        pointLightShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/point_light.fsh");
        pointLightBlurShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/point_light_blur.fsh");
        compositeShader = new SkyShaderProgram("/assets/optimshader/shaders/fullscreen_quad.vsh", "/assets/optimshader/shaders/radiance_composite.fsh");
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
    }

    private boolean ensurePointLightFbos(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        int targetW = Math.max(64, fullW / 2);
        int targetH = Math.max(64, fullH / 2);
        if (plRawFbo != 0 && plBlurFbo != 0 && plW == targetW && plH == targetH) {
            return true;
        }
        if (plRawTex != 0) { GL11.glDeleteTextures(plRawTex); plRawTex = 0; }
        if (plRawFbo != 0) { GL30.glDeleteFramebuffers(plRawFbo); plRawFbo = 0; }
        if (plBlurTex != 0) { GL11.glDeleteTextures(plBlurTex); plBlurTex = 0; }
        if (plBlurFbo != 0) { GL30.glDeleteFramebuffers(plBlurFbo); plBlurFbo = 0; }
        plRawTex = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        plRawFbo = GlUtils.createColorFbo(plRawTex);
        plBlurTex = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        plBlurFbo = GlUtils.createColorFbo(plBlurTex);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        if (plRawFbo == 0 || plBlurFbo == 0) {
            if (plRawTex != 0)  { GL11.glDeleteTextures(plRawTex); plRawTex = 0; }
            if (plRawFbo != 0)  { GL30.glDeleteFramebuffers(plRawFbo); plRawFbo = 0; }
            if (plBlurTex != 0) { GL11.glDeleteTextures(plBlurTex); plBlurTex = 0; }
            if (plBlurFbo != 0) { GL30.glDeleteFramebuffers(plBlurFbo); plBlurFbo = 0; }
            plW = 0; plH = 0;
            return false;
        }
        plW = targetW;
        plH = targetH;
        return true;
    }

    private boolean ensureHalfResFbos(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        int targetW = Math.max(64, fullW / 4);
        int targetH = Math.max(64, fullH / 4);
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
            giHistTex[i] = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
            giHistFbo[i] = GlUtils.createColorFbo(giHistTex[i]);
        }
        giBlurTex  = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        giBlurFbo  = GlUtils.createColorFbo(giBlurTex);
        giFinalTex = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        giFinalFbo = GlUtils.createColorFbo(giFinalTex);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);

        if (giHistFbo[0] == 0 || giHistFbo[1] == 0 || giBlurFbo == 0 || giFinalFbo == 0) {
            for (int i = 0; i < 2; i++) {
                if (giHistTex[i] != 0) { GL11.glDeleteTextures(giHistTex[i]); giHistTex[i] = 0; }
                if (giHistFbo[i] != 0) { GL30.glDeleteFramebuffers(giHistFbo[i]); giHistFbo[i] = 0; }
            }
            if (giBlurTex != 0)  { GL11.glDeleteTextures(giBlurTex); giBlurTex = 0; }
            if (giBlurFbo != 0)  { GL30.glDeleteFramebuffers(giBlurFbo); giBlurFbo = 0; }
            if (giFinalTex != 0) { GL11.glDeleteTextures(giFinalTex); giFinalTex = 0; }
            if (giFinalFbo != 0) { GL30.glDeleteFramebuffers(giFinalFbo); giFinalFbo = 0; }
            giW = 0; giH = 0;
            return false;
        }
        giW = targetW;
        giH = targetH;
        hasPrevFrame = false;
        return true;
    }

    public void renderAfterEntities(
        FrameContext fc,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        WorldSurfaceMap surfaceMap,
        TerrainShadowPass terrainShadowPass,
        OptimWaterPass optimWaterPass,
        CloudTextures cloudTextures,
        CloudMap2D midCloudsMap,
        CloudMap2D highCloudsMap,
        int cloudBufferTex,
        float minCloudY
    ) {
        compositedLastFrame = false;
        if (fc.world != lastWorld) {
            lastWorld = fc.world;
            hasPrevFrame = false;
        } else if (hasPrevFrame && prevCamPos.distanceSquared(fc.camX, fc.camY, fc.camZ) > 256.0f) {
            hasPrevFrame = false;
        }
        if (spectrum.spectrumRevision != lastSpectrumRev) {
            lastSpectrumRev = spectrum.spectrumRevision;
            hasPrevFrame = false;
        }
        if (!optimWaterPass.hasOpaqueSnapshot()) return;
        boolean isEndWater = (fc.isEnd && fc.camera.getSubmersionType() == CameraSubmersionType.WATER);
        if (fc.camera.getSubmersionType() != CameraSubmersionType.NONE && !isEndWater) { hasPrevFrame = false; return; }

        boolean isNether    = fc.isNether;
        boolean isEnd       = fc.isEnd;
        boolean isOverworld = fc.isOverworld;
        boolean doTerrainFx = !isEndWater && terrainShadowPass.isReadyThisFrame();
        boolean doGi        = !isEndWater && (spectrum.giMode != 0);
        boolean doWet       = (isOverworld && uniforms.terrainWetness > 0.015f);
        boolean doNight     = (isOverworld && uniforms.manualSpectrum > 0.01f && Math.max(Math.max(uniforms.nightFactor, uniforms.twilightDark), uniforms.mcVanillaNight) > 0.01f);
        boolean doHaze      = (isNether || isEnd || uniforms.hazeDensity > 0.005f);
        boolean doSheen     = (isOverworld && Math.max(uniforms.sunsetFactor, uniforms.duskFactor) > 0.02f && uniforms.nightFactor < 0.90f);
        boolean doCloud     = (isOverworld && cloudBufferTex > 0 && minCloudY < 500.0f);
        boolean doLights    = (OptimPostPass.activePointLightCount > 0);
        boolean doLightning = (isOverworld && uniforms.lightningFlash > 0.005f);
        if (!doTerrainFx && !doGi && !doWet && !doNight && !doHaze && !doSheen && !doCloud && !doLights && !doLightning) {
            hasPrevFrame = false;
            return;
        }
        ensureInit();
        int fullW = fc.viewport[2];
        int fullH = fc.viewport[3];
        if (fullW != optimWaterPass.getSnapW() || fullH != optimWaterPass.getSnapH()) return;
        if (doGi && !ensureHalfResFbos(fullW, fullH, fc.prevDrawFbo, fc.prevReadFbo)) {
            doGi = false;
            hasPrevFrame = false;
            if (!doTerrainFx && !doWet && !doNight && !doHaze && !doSheen && !doCloud && !doLights && !doLightning) return;
        }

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
                GpuPassProfiler.begin(GpuPassProfiler.Pass.GI);

                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, giHistFbo[writeIdx]);
                GL11.glViewport(0, 0, giW, giH);

                GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColor);
                GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
                GL13.glActiveTexture(GL13.GL_TEXTURE6); GL11.glBindTexture(GL11.GL_TEXTURE_2D, giHistTex[readIdx]);
                GL13.glActiveTexture(GL13.GL_TEXTURE9); GL11.glBindTexture(GL11.GL_TEXTURE_2D, isOverworld ? surfaceMap.getHeightmapTex() : GlUtils.getDummyTex2D());

                cascadeShader.bind();
                cascadeShader.setUniform1i("uOpaqueColorTex", 1);
                cascadeShader.setUniform1i("uOpaqueDepthTex", 2);
                cascadeShader.setUniform1i("uPrevGiTex", 6);
                cascadeShader.setUniform1i("uWorldHeightmap", 9);

                cascadeShader.setUniformMatrix4f("uProj", fc.projMat);
                cascadeShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
                cascadeShader.setUniformMatrix4f("uInvProj", fc.invProj);
                cascadeShader.setUniformMatrix4f("uInvViewMat", fc.invView);
                cascadeShader.setUniformMatrix4f("uPrevViewProj", prevViewProj);

                cascadeShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
                cascadeShader.setUniform3f("uPrevCamPos", prevCamPos.x, prevCamPos.y, prevCamPos.z);

                cascadeShader.setUniform3f("uSkyZenith", uniforms.skyZenith.x, uniforms.skyZenith.y, uniforms.skyZenith.z);
                cascadeShader.setUniform3f("uSkyHorizon", uniforms.skyHorizon.x, uniforms.skyHorizon.y, uniforms.skyHorizon.z);
                cascadeShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
                cascadeShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
                cascadeShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
                cascadeShader.setUniform1f("uNightFactor", uniforms.nightFactor);
                cascadeShader.setUniform1f("uStormDarken", uniforms.stormDarken);

                cascadeShader.setUniform2f("uHeightCenterXZ", surfaceMap.getCenterX(), surfaceMap.getCenterZ());
                cascadeShader.setUniform1f("uHeightSpan", surfaceMap.getSpan());
                cascadeShader.setUniform2f("uHeightOriginUv", surfaceMap.getOriginUvX(), surfaceMap.getOriginUvZ());
                cascadeShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
                cascadeShader.setUniform1i("uFrameIndex", frameIndex);
                cascadeShader.setUniform1i("uHasPrevFrame", hasPrevFrame ? 1 : 0);
                cascadeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
                cascadeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
                cascadeShader.setUniform3f("uNetherFogCol", spectrum.activeNetherFogColor.x, spectrum.activeNetherFogColor.y, spectrum.activeNetherFogColor.z);

                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                cascadeShader.unbind();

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
                GpuPassProfiler.end();

                pingIdx = 1 - pingIdx;
                net.minecraft.client.MinecraftClient mcRw = net.minecraft.client.MinecraftClient.getInstance();
                if (mcRw == null || !mcRw.isPaused()) frameIndex++;
                prevViewProj.set(fc.projMat).mul(fc.viewMat);
                prevCamPos.set(fc.camX, fc.camY, fc.camZ);
                hasPrevFrame = true;
            } else {
                hasPrevFrame = false;
            }
            int plCount = Math.min(OptimPostPass.activePointLightCount, OptimPostPass.MAX_POINT_LIGHTS);
            boolean hasPointLightTex = false;
            if (doLights && plCount > 0) {
                float p00 = (float) Math.sqrt(fc.projMat.m00() * fc.projMat.m00() + fc.projMat.m10() * fc.projMat.m10() + fc.projMat.m20() * fc.projMat.m20()) * 0.5f;
                float p11 = (float) Math.sqrt(fc.projMat.m01() * fc.projMat.m01() + fc.projMat.m11() * fc.projMat.m11() + fc.projMat.m21() * fc.projMat.m21()) * 0.5f;
                float minU = 2.0f, minV = 2.0f, maxU = -1.0f, maxV = -1.0f;
                for (int li = 0; li < plCount; li++) {
                    int o = li * 4;
                    tmpLightV4.set(OptimPostPass.activePointLightPos[o], OptimPostPass.activePointLightPos[o + 1], OptimPostPass.activePointLightPos[o + 2], 1.0f);
                    fc.viewMat.transform(tmpLightV4);
                    float vx = tmpLightV4.x, vy = tmpLightV4.y, vz = tmpLightV4.z;
                    pointLightViewPos[o]     = vx;
                    pointLightViewPos[o + 1] = vy;
                    pointLightViewPos[o + 2] = vz;
                    pointLightViewPos[o + 3] = OptimPostPass.activePointLightClearance[li];
                    float maxR = OptimPostPass.activePointLightPos[o + 3] * 1.55f;
                    if (vz - maxR > -0.05f) continue;
                    if (vz + maxR > -0.25f) {
                        minU = 0.0f; minV = 0.0f; maxU = 1.0f; maxV = 1.0f;
                    } else {
                        tmpClipV4.set(vx, vy, vz, 1.0f);
                        fc.projMat.transform(tmpClipV4);
                        if (tmpClipV4.w > 0.05f) {
                            float scrU = (tmpClipV4.x / tmpClipV4.w) * 0.5f + 0.5f;
                            float scrV = (tmpClipV4.y / tmpClipV4.w) * 0.5f + 0.5f;
                            float nearZ = Math.max(-vz - maxR, 0.25f);
                            float stretchX = 1.0f + Math.min(Math.abs(scrU - 0.5f) * 2.0f, 1.6f) * 0.50f;
                            float stretchY = 1.0f + Math.min(Math.abs(scrV - 0.5f) * 2.0f, 1.6f) * 0.50f;
                            float du = (maxR * p00 * stretchX) / nearZ + 0.06f;
                            float dv = (maxR * p11 * stretchY) / nearZ + 0.06f;
                            if (scrU - du < minU) minU = scrU - du;
                            if (scrV - dv < minV) minV = scrV - dv;
                            if (scrU + du > maxU) maxU = scrU + du;
                            if (scrV + dv > maxV) maxV = scrV + dv;
                        }
                    }
                }
                lightBoundsArr[0] = Math.max(0.0f, minU);
                lightBoundsArr[1] = Math.max(0.0f, minV);
                lightBoundsArr[2] = Math.min(1.0f, maxU);
                lightBoundsArr[3] = Math.min(1.0f, maxV);
                if (lightBoundsArr[2] > lightBoundsArr[0] && lightBoundsArr[3] > lightBoundsArr[1]
                        && ensurePointLightFbos(fullW, fullH, fc.prevDrawFbo, fc.prevReadFbo)) {
                    RenderSystem.disableDepthTest();
                    GpuPassProfiler.begin(GpuPassProfiler.Pass.POINT_LIGHT);
                    try {
                    int plPad = 4;
                    int plSx0 = Math.max(0, (int) Math.floor(lightBoundsArr[0] * plW) - plPad);
                    int plSy0 = Math.max(0, (int) Math.floor(lightBoundsArr[1] * plH) - plPad);
                    int plSx1 = Math.min(plW, (int) Math.ceil(lightBoundsArr[2] * plW) + plPad);
                    int plSy1 = Math.min(plH, (int) Math.ceil(lightBoundsArr[3] * plH) + plPad);
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                    GL11.glScissor(plSx0, plSy0, Math.max(1, plSx1 - plSx0), Math.max(1, plSy1 - plSy0));
                    GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, plRawFbo);
                    GL11.glViewport(0, 0, plW, plH);
                    GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
                    GL13.glActiveTexture(GL13.GL_TEXTURE9); GL11.glBindTexture(GL11.GL_TEXTURE_2D, isOverworld ? surfaceMap.getHeightmapTex() : GlUtils.getDummyTex2D());
                    pointLightShader.bind();
                    pointLightShader.setUniform1i("uOpaqueDepthTex", 2);
                    pointLightShader.setUniform1i("uWorldHeightmap", 9);
                    pointLightShader.setUniformMatrix4f("uProj", fc.projMat);
                    pointLightShader.setUniformMatrix4f("uInvProj", fc.invProj);
                    pointLightShader.setUniformMatrix4f("uInvViewMat", fc.invView);
                    pointLightShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
                    pointLightShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
                    pointLightShader.setUniform2f("uHalfInvRes", 1.0f / plW, 1.0f / plH);
                    pointLightShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
                    pointLightShader.setUniform1f("uTime", fc.elapsedSec);
                    pointLightShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
                    pointLightShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
                    pointLightShader.setUniform1f("uNightFactor", uniforms.nightFactor);
                    pointLightShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
                    pointLightShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
                    pointLightShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
                    pointLightShader.setUniform1f("uFogEnd", Math.max(RenderSystem.getShaderFogEnd(), 4.0f));
                    pointLightShader.setUniform1i("uIsNether", isNether ? 1 : 0);
                    pointLightShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
                    pointLightShader.setUniform2f("uHeightCenterXZ", surfaceMap.getCenterX(), surfaceMap.getCenterZ());
                    pointLightShader.setUniform1f("uHeightSpan", surfaceMap.getSpan());
                    pointLightShader.setUniform2f("uHeightOriginUv", surfaceMap.getOriginUvX(), surfaceMap.getOriginUvZ());
                    pointLightShader.setUniform1i("uPointLightCount", plCount);
                    pointLightShader.setUniform1i("uHandLightIdx", OptimPostPass.activeHandLightIdx);
                    pointLightShader.setUniform4fv("uLightBounds", lightBoundsArr);
                    pointLightShader.setUniform4fv("uPointLightPos", OptimPostPass.activePointLightPos);
                    pointLightShader.setUniform4fv("uPointLightViewPos", pointLightViewPos);
                    pointLightShader.setUniform4fv("uPointLightCol", OptimPostPass.activePointLightCol);
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                    pointLightShader.unbind();

                    GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, plBlurFbo);
                    GL11.glViewport(0, 0, plW, plH);
                    GL13.glActiveTexture(GL13.GL_TEXTURE0); GL11.glBindTexture(GL11.GL_TEXTURE_2D, plRawTex);
                    GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
                    pointLightBlurShader.bind();
                    pointLightBlurShader.setUniform1i("uPointLightRawTex", 0);
                    pointLightBlurShader.setUniform1i("uOpaqueDepthTex", 2);
                    pointLightBlurShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
                    pointLightBlurShader.setUniform2f("uHalfInvRes", 1.0f / plW, 1.0f / plH);
                    pointLightBlurShader.setUniform4fv("uLightBounds", lightBoundsArr);
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                    pointLightBlurShader.unbind();
                    hasPointLightTex = true;
                    } finally {
                        GL11.glDisable(GL11.GL_SCISSOR_TEST);
                        GpuPassProfiler.end();
                    }
                }
            }
            fc.restoreFboAndViewport();
            if (isNether) {
                RenderSystem.disableDepthTest();
            } else {
                RenderSystem.enableDepthTest();
                RenderSystem.depthFunc(GL11.GL_GREATER);
            }

            cloudTextures.bindWeather(0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColor);
            GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepth);
            int dummy2D = GlUtils.getDummyTex2D();
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, doTerrainFx ? terrainShadowPass.getTerrainFxTex() : dummy2D);
            if (isOverworld) {
                midCloudsMap.bind(4);
                highCloudsMap.bind(5);
            } else {
                GL13.glActiveTexture(GL13.GL_TEXTURE4); GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummy2D);
                GL13.glActiveTexture(GL13.GL_TEXTURE5); GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummy2D);
            }
            GL13.glActiveTexture(GL13.GL_TEXTURE6); GL11.glBindTexture(GL11.GL_TEXTURE_2D, (doGi && giFinalTex != 0) ? giFinalTex : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE7); GL11.glBindTexture(GL11.GL_TEXTURE_2D, (doCloud && cloudBufferTex != 0) ? cloudBufferTex : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE8); GL11.glBindTexture(GL11.GL_TEXTURE_2D, (isOverworld && terrainShadowPass.getCloudShadowTex() != 0) ? terrainShadowPass.getCloudShadowTex() : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE9); GL11.glBindTexture(GL11.GL_TEXTURE_2D, (isOverworld && surfaceMap.getHeightmapTex() != 0) ? surfaceMap.getHeightmapTex() : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE10); GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasPointLightTex ? plBlurTex : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE11); GL11.glBindTexture(GL11.GL_TEXTURE_2D, (isOverworld && surfaceMap.getWaterMapTex() != 0) ? surfaceMap.getWaterMapTex() : dummy2D);

            compositeShader.bind();
            compositeShader.setUniform1i("uCloudWeatherMap", 0);
            compositeShader.setUniform1i("uOpaqueColorTex", 1);
            compositeShader.setUniform1i("uOpaqueDepthTex", 2);
            compositeShader.setUniform1i("uTerrainFxTex", 3);
            compositeShader.setUniform1i("uHasTerrainFx", doTerrainFx ? 1 : 0);
            compositeShader.setUniform1f("uTerrainAoStrength", terrainShadowPass.getAoStrength());
            compositeShader.setUniform1f("uTerrainAoFloor", terrainShadowPass.getAoFloor());
            compositeShader.setUniform1i("uMidClouds2D", 4);
            compositeShader.setUniform1i("uHighClouds2D", 5);
            compositeShader.setUniform1i("uGiTex", 6);
            compositeShader.setUniform1i("uCloudBuffer2D", 7);
            compositeShader.setUniform1i("uHasCloudBuffer", doCloud ? 1 : 0);
            compositeShader.setUniform1f("uMinCloudY", minCloudY);
            compositeShader.setUniform1i("uCloudShadowMap", 8);
            compositeShader.setUniform1i("uWorldHeightmap", 9);
            compositeShader.setUniform1i("uWaterHeightmap", 11);

            compositeShader.setUniformMatrix4f("uProj", fc.projMat);
            compositeShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
            compositeShader.setUniformMatrix4f("uInvProj", fc.invProj);
            compositeShader.setUniformMatrix4f("uViewMat", fc.viewMat);
            compositeShader.setUniformMatrix4f("uInvViewMat", fc.invView);

            compositeShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
            compositeShader.setUniform1f("uCamOutdoor", isOverworld ? surfaceMap.sampleCamOutdoor(fc.camX, fc.camY, fc.camZ) : 1.0f);
            compositeShader.setUniform1f("uTime", fc.elapsedSec);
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
            compositeShader.setUniform1i("uPointLightTex", 10);
            compositeShader.setUniform1i("uHasPointLightTex", hasPointLightTex ? 1 : 0);
            compositeShader.setUniform1i("uPointLightCount", hasPointLightTex ? plCount : 0);
            compositeShader.setUniform1i("uHandLightIdx", OptimPostPass.activeHandLightIdx);
            if (hasPointLightTex) {
                compositeShader.setUniform4fv("uLightBounds", lightBoundsArr);
                if (doNight || doWet) {
                    compositeShader.setUniform4fv("uPointLightPos", OptimPostPass.activePointLightPos);
                }
                if (doWet) {
                    compositeShader.setUniform4fv("uPointLightCol", OptimPostPass.activePointLightCol);
                }
            }
            float effHaze = (fc.camera.getSubmersionType() == CameraSubmersionType.NONE) ? uniforms.hazeDensity : 0.0f;
            Vector3f sLin = uniforms.getSunLin();
            compositeShader.setUniform3f("uSunLin", sLin.x, sLin.y, sLin.z);
            uniforms.uploadHazeUniforms(compositeShader, fc.camY, (lastWorld != null) ? (float) lastWorld.getSeaLevel() : 63.0f, effHaze);
            compositeShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
            compositeShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
            compositeShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            compositeShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            compositeShader.setUniform1f("uRainMorph", uniforms.rainMorph);
            compositeShader.setUniform1f("uStratusMist", isOverworld ? uniforms.stratusMist : 0.0f);
            compositeShader.setUniform1f("uTerrainWetness", uniforms.terrainWetness);
            compositeShader.setUniform1i("uForceWet", (isOverworld && spectrum.wetMode == 1) ? 1 : 0);
            compositeShader.setUniform1f("uLightningFlash", isOverworld ? uniforms.lightningFlash : 0.0f);
            compositeShader.setUniform1i("uGiEnabled", doGi ? 1 : 0);
            compositeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
            compositeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
            compositeShader.setUniform1i("uWaterPassActive", (isOverworld && spectrum.waterMode != 2 && !net.minecraft.client.MinecraftClient.isFabulousGraphicsOrBetter()) ? 1 : 0);
            compositeShader.setUniform3f("uNetherFogCol", spectrum.activeNetherFogColor.x, spectrum.activeNetherFogColor.y, spectrum.activeNetherFogColor.z);
            compositeShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
            compositeShader.setUniform1f("uFogEnd", Math.max(RenderSystem.getShaderFogEnd(), 4.0f));

            compositeShader.setUniform2f("uHeightCenterXZ", surfaceMap.getCenterX(), surfaceMap.getCenterZ());
            compositeShader.setUniform1f("uHeightSpan", surfaceMap.getSpan());
            compositeShader.setUniform2f("uHeightOriginUv", surfaceMap.getOriginUvX(), surfaceMap.getOriginUvZ());
            compositeShader.setUniform2f("uShadowCenterXZ", terrainShadowPass.getShadowCenterX(), terrainShadowPass.getShadowCenterZ());
            compositeShader.setUniform1f("uShadowSpan", terrainShadowPass.getShadowSpan());
            compositeShader.setUniform1f("uShadowRefY", terrainShadowPass.getShadowRefY());

            GpuPassProfiler.begin(GpuPassProfiler.Pass.RADIANCE_COMP);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GpuPassProfiler.end();
            compositeShader.unbind();
            compositedLastFrame = true;
        } finally {
            for (int u = 11; u >= 3; u--) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            }
        }
    }

    public void destroy() {
        if (cascadeShader != null) { cascadeShader.destroy(); cascadeShader = null; }
        if (bilateralShader != null) { bilateralShader.destroy(); bilateralShader = null; }
        if (pointLightShader != null) { pointLightShader.destroy(); pointLightShader = null; }
        if (pointLightBlurShader != null) { pointLightBlurShader.destroy(); pointLightBlurShader = null; }
        if (compositeShader != null) { compositeShader.destroy(); compositeShader = null; }
        for (int i = 0; i < 2; i++) {
            if (giHistTex[i] != 0) { GL11.glDeleteTextures(giHistTex[i]); giHistTex[i] = 0; }
            if (giHistFbo[i] != 0) { GL30.glDeleteFramebuffers(giHistFbo[i]); giHistFbo[i] = 0; }
        }
        if (giBlurTex != 0)  { GL11.glDeleteTextures(giBlurTex); giBlurTex = 0; }
        if (giBlurFbo != 0)  { GL30.glDeleteFramebuffers(giBlurFbo); giBlurFbo = 0; }
        if (giFinalTex != 0) { GL11.glDeleteTextures(giFinalTex); giFinalTex = 0; }
        if (giFinalFbo != 0) { GL30.glDeleteFramebuffers(giFinalFbo); giFinalFbo = 0; }
        if (plRawTex != 0) { GL11.glDeleteTextures(plRawTex); plRawTex = 0; }
        if (plRawFbo != 0) { GL30.glDeleteFramebuffers(plRawFbo); plRawFbo = 0; }
        if (plBlurTex != 0) { GL11.glDeleteTextures(plBlurTex); plBlurTex = 0; }
        if (plBlurFbo != 0) { GL30.glDeleteFramebuffers(plBlurFbo); plBlurFbo = 0; }
    }
}