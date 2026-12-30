package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.vehicle.BoatEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL30;

/**
 * Phase 2 Optim River Physical Optical Water Pass (backed by shared toroidal WorldSurfaceMap).
 */
public class OptimWaterPass {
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

    private final BlockPos.Mutable mutablePos = new BlockPos.Mutable();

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
    private ClientWorld lastWakeWorld = null;

    private boolean opaqueCaptured = false;
    private boolean opaqueColorLit = false;

    public boolean isReadyToRender(SkySpectrumController spectrum, Camera camera) {
        return opaqueCaptured
            && spectrum.waterMode != 2
            && !MinecraftClient.isFabulousGraphicsOrBetter()
            && camera.getSubmersionType() != CameraSubmersionType.LAVA
            && camera.getSubmersionType() != CameraSubmersionType.POWDER_SNOW;
    }

    public void ensureInit() {
        if (waterShader != null) return;
        waterShader = new SkyShaderProgram(
            "/assets/optimshader/shaders/fullscreen_quad.vsh",
            "/assets/optimshader/shaders/optim_water.fsh"
        );
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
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

    private boolean ensureSnapshots(int w, int h, int srcDepthTex, int prevDrawFbo, int prevReadFbo) {
        w = Math.max(64, w);
        h = Math.max(64, h);
        int depthFmt = getDepthInternalFormat(srcDepthTex, w, h);
        if (opaqueFbo != 0 && transDepthFbo != 0 && snapW == w && snapH == h && snapDepthFmt == depthFmt) {
            return true;
        }

        if (opaqueColorTex != 0) { GL11.glDeleteTextures(opaqueColorTex); opaqueColorTex = 0; }
        if (opaqueDepthTex != 0) { GL11.glDeleteTextures(opaqueDepthTex); opaqueDepthTex = 0; }
        if (opaqueFbo != 0)      { GL30.glDeleteFramebuffers(opaqueFbo); opaqueFbo = 0; }
        if (transDepthTex != 0)  { GL11.glDeleteTextures(transDepthTex); transDepthTex = 0; }
        if (transDepthFbo != 0)  { GL30.glDeleteFramebuffers(transDepthFbo); transDepthFbo = 0; }

        boolean isDepthStencil = (depthFmt == GL30.GL_DEPTH24_STENCIL8 || depthFmt == GL30.GL_DEPTH32F_STENCIL8);
        int depthAttach = isDepthStencil ? GL30.GL_DEPTH_STENCIL_ATTACHMENT : GL30.GL_DEPTH_ATTACHMENT;

        opaqueColorTex = GlUtils.createTex2D(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, w, h, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        opaqueDepthTex = GlUtils.createDepthTex(w, h, depthFmt);
        opaqueFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, opaqueFbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, opaqueColorTex, 0);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, depthAttach, GL11.GL_TEXTURE_2D, opaqueDepthTex, 0);
        int st1 = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);

        transDepthTex = GlUtils.createDepthTex(w, h, depthFmt);
        transDepthFbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, transDepthFbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, depthAttach, GL11.GL_TEXTURE_2D, transDepthTex, 0);
        GL11.glDrawBuffer(GL11.GL_NONE);
        GL11.glReadBuffer(GL11.GL_NONE);
        int st2 = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);

        if (st1 != GL30.GL_FRAMEBUFFER_COMPLETE || st2 != GL30.GL_FRAMEBUFFER_COMPLETE) {
            if (opaqueColorTex != 0) { GL11.glDeleteTextures(opaqueColorTex); opaqueColorTex = 0; }
            if (opaqueDepthTex != 0) { GL11.glDeleteTextures(opaqueDepthTex); opaqueDepthTex = 0; }
            if (opaqueFbo != 0)      { GL30.glDeleteFramebuffers(opaqueFbo); opaqueFbo = 0; }
            if (transDepthTex != 0)  { GL11.glDeleteTextures(transDepthTex); transDepthTex = 0; }
            if (transDepthFbo != 0)  { GL30.glDeleteFramebuffers(transDepthFbo); transDepthFbo = 0; }
            snapW = 0; snapH = 0; snapDepthFmt = 0;
            return false;
        }
        snapW = w;
        snapH = h;
        snapDepthFmt = depthFmt;
        return true;
    }

    private void updateKelvinWakes(ClientWorld world, float camX, float camZ, java.util.List<Entity> wakeEntities) {
        long now = System.nanoTime();
        boolean paused = (MinecraftClient.getInstance() != null && MinecraftClient.getInstance().isPaused());
        float dt = (paused || lastWakeNanos == 0L) ? (paused ? 0.0f : 0.016f) : Math.min((now - lastWakeNanos) * 1e-9f, 0.12f);
        lastWakeNanos = now;

        for (int i = 0; i < MAX_TRAIL_WAKES; i++) {
            if (trailStrength[i] > 0.0f) {
                trailAge[i] += dt;
                if (trailAge[i] > 4.5f) trailStrength[i] = 0.0f;
            }
        }

        if (world != lastWakeWorld) {
            lastWakeWorld = world;
            for (int i = 0; i < MAX_TRAIL_WAKES; i++) trailStrength[i] = 0.0f;
        }
        liveWakeCount = 0;
        if (world == null) return;

        trailEmitAccum += dt;
        boolean emitTrail = trailEmitAccum >= 0.16f;
        if (emitTrail) trailEmitAccum = 0.0f;
        int trailEmittedThisTick = 0;

        if (wakeEntities == null) return;
        for (int ei = 0; ei < wakeEntities.size(); ei++) {
            Entity e = wakeEntities.get(ei);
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

            if (emitTrail && (isBoat || isPlayer || trailEmittedThisTick < 1) && trailEmittedThisTick < 2) {
                trailX[trailCursor] = (float) pos.x;
                trailZ[trailCursor] = (float) pos.z;
                trailAge[trailCursor] = 0.0f;
                trailStrength[trailCursor] = Math.min(1.0f, speed * 4.5f);
                trailCursor = (trailCursor + 1) % MAX_TRAIL_WAKES;
                trailEmittedThisTick++;
            }
        }
    }

    public void captureOpaqueSnapshot(FrameContext fc, SkySpectrumController spectrum, float terrainWetness, boolean forceCapture) {
        opaqueCaptured = false;
        opaqueColorLit = false;
        boolean waterEnabled = (spectrum.waterMode != 2) && !MinecraftClient.isFabulousGraphicsOrBetter();
        if (!forceCapture && !waterEnabled && spectrum.giMode == 0 && terrainWetness <= 0.015f && spectrum.hazeDensity <= 0.005f && spectrum.syncWorldTime) return;
        if (fc.camera.getSubmersionType() == CameraSubmersionType.LAVA || fc.camera.getSubmersionType() == CameraSubmersionType.POWDER_SNOW) return;

        int srcDepth = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
        if (srcDepth <= 0) return;

        ensureInit();
        if (fc.viewport[2] <= 0 || fc.viewport[3] <= 0) return;
        if (!ensureSnapshots(fc.viewport[2], fc.viewport[3], srcDepth, fc.prevDrawFbo, fc.prevReadFbo)) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, opaqueFbo);
        GpuPassProfiler.begin(GpuPassProfiler.Pass.BLITS);
        GL30.glBlitFramebuffer(
            fc.viewport[0], fc.viewport[1], fc.viewport[0] + fc.viewport[2], fc.viewport[1] + fc.viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GpuPassProfiler.end();

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevReadFbo);
        opaqueCaptured = true;
    }

    public void captureLitOpaqueColor(FrameContext fc) {
        if (!opaqueCaptured || opaqueFbo == 0) return;
        if (fc.viewport[2] != snapW || fc.viewport[3] != snapH) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, opaqueFbo);
        GpuPassProfiler.begin(GpuPassProfiler.Pass.BLITS);
        GL30.glBlitFramebuffer(
            fc.viewport[0], fc.viewport[1], fc.viewport[0] + fc.viewport[2], fc.viewport[1] + fc.viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_COLOR_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GpuPassProfiler.end();
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevReadFbo);
        opaqueColorLit = true;
    }

    public void renderWaterPass(
        FrameContext fc,
        CloudUniforms uniforms,
        SkySpectrumController spectrum,
        WorldSurfaceMap surfaceMap,
        TerrainShadowPass terrainShadowPass,
        CloudTextures cloudTextures,
        CloudMap2D midCloudsMap,
        CloudMap2D highCloudsMap,
        java.util.List<Entity> wakeEntities
    ) {
        if (!isReadyToRender(spectrum, fc.camera)) return;
        if (fc.viewport[2] != snapW || fc.viewport[3] != snapH) return;

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, transDepthFbo);
        GpuPassProfiler.begin(GpuPassProfiler.Pass.BLITS);
        GL30.glBlitFramebuffer(
            fc.viewport[0], fc.viewport[1], fc.viewport[0] + fc.viewport[2], fc.viewport[1] + fc.viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_DEPTH_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GpuPassProfiler.end();
        fc.restoreFboAndViewport();

        try {
            updateKelvinWakes(fc.world, fc.camX, fc.camZ, wakeEntities);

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

            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_GREATER);
            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.disableBlend();

            cloudTextures.bindWeather(0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueColorTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, opaqueDepthTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, transDepthTex);
            midCloudsMap.bind(4);
            highCloudsMap.bind(5);
            GL13.glActiveTexture(GL13.GL_TEXTURE6);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, surfaceMap.getHeightmapTex());
            cloudTextures.bindWaterDeriv(7);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getCloudShadowTex());
            GL13.glActiveTexture(GL13.GL_TEXTURE9);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, surfaceMap.getWaterMapTex());
            GL13.glActiveTexture(GL13.GL_TEXTURE10); GL11.glBindTexture(GL11.GL_TEXTURE_2D, terrainShadowPass.getTerrainShadowTex());

            waterShader.bind();
            waterShader.setUniform1i("uCloudWeatherMap", 0);
            waterShader.setUniform1i("uOpaqueColorTex", 1);
            waterShader.setUniform1i("uOpaqueDepthTex", 2);
            waterShader.setUniform1i("uTransDepthTex", 3);
            waterShader.setUniform1i("uMidClouds2D", 4);
            waterShader.setUniform1i("uHighClouds2D", 5);
            waterShader.setUniform1i("uWorldHeightmap", 6);
            waterShader.setUniform1i("uWaterDerivMap", 7);
            waterShader.setUniform1i("uCloudShadowMap", 8);
            waterShader.setUniform1i("uWaterHeightmap", 9);
            waterShader.setUniform1i("uTerrainShadowMap", 10);

            waterShader.setUniform2f("uHeightCenterXZ", surfaceMap.getCenterX(), surfaceMap.getCenterZ());
            waterShader.setUniform1f("uHeightSpan", surfaceMap.getSpan());
            waterShader.setUniform2f("uHeightOriginUv", surfaceMap.getOriginUvX(), surfaceMap.getOriginUvZ());

            waterShader.setUniformMatrix4f("uProj", fc.projMat);
            waterShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
            waterShader.setUniformMatrix4f("uInvProj", fc.invProj);
            waterShader.setUniformMatrix4f("uViewMat", fc.viewMat);
            waterShader.setUniformMatrix4f("uInvViewMat", fc.invView);

            waterShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
            waterShader.setUniform1f("uTime", fc.elapsedSec);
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
            waterShader.setUniform1i("uHandLightIdx", OptimPostPass.activeHandLightIdx);
            if (OptimPostPass.activePointLightCount > 0) {
                waterShader.setUniform4fv("uPointLightPos", OptimPostPass.activePointLightPos);
                waterShader.setUniform4fv("uPointLightCol", OptimPostPass.activePointLightCol);
            }
            Vector3f sLin = uniforms.getSunLin();
            waterShader.setUniform3f("uSunLin", sLin.x, sLin.y, sLin.z);
            uniforms.uploadHazeUniforms(waterShader, fc.camY, (fc.world != null) ? (float) fc.world.getSeaLevel() : 63.0f, uniforms.hazeDensity);
            waterShader.setUniform1f("uManualSpectrum", uniforms.manualSpectrum);
            waterShader.setUniform1f("uMcVanillaNight", uniforms.mcVanillaNight);
            waterShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            waterShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            waterShader.setUniform1f("uRainMorph", uniforms.rainMorph);
            waterShader.setUniform1i("uAllowRainRipples", (spectrum.wetMode != 2) ? 1 : 0);
            waterShader.setUniform1f("uStratusMist", uniforms.stratusMist);
            waterShader.setUniform1f("uLightningFlash", uniforms.lightningFlash);
            waterShader.setUniform1f("uFogStart", RenderSystem.getShaderFogStart());
            waterShader.setUniform1f("uFogEnd", Math.max(RenderSystem.getShaderFogEnd(), 4.0f));
            waterShader.setUniform1i("uWaterMode", spectrum.waterMode);
            waterShader.setUniform1i("uCameraUnderwater", fc.camera.getSubmersionType() == CameraSubmersionType.WATER ? 1 : 0);
            waterShader.setUniform1i("uOpaqueAlreadyLit", opaqueColorLit ? 1 : 0);

            waterShader.setUniform2f("uShadowCenterXZ", terrainShadowPass.getShadowCenterX(), terrainShadowPass.getShadowCenterZ());
            waterShader.setUniform1f("uShadowSpan", terrainShadowPass.getShadowSpan());
            waterShader.setUniform1f("uShadowRefY", terrainShadowPass.getShadowRefY());
            waterShader.setUniform1f("uSeaLevel", fc.world != null ? (float) fc.world.getSeaLevel() : 63.0f);

            waterShader.setUniform1i("uLiveWakeCount", liveWakeCount);
            if (liveWakeCount > 0) {
                waterShader.setUniform4fv("uLiveWakePos", liveWakePos);
                waterShader.setUniform4fv("uLiveWakeDir", liveWakeDir);
            }
            waterShader.setUniform1i("uTrailWakeCount", activeTrailCount);
            if (activeTrailCount > 0) {
                waterShader.setUniform4fv("uTrailWakes", trailUniforms);
            }

            GpuPassProfiler.begin(GpuPassProfiler.Pass.WATER);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GpuPassProfiler.end();
            waterShader.unbind();
        } finally {
            for (int u = 10; u >= 3; u--) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            }
        }
    }

    public int capturePostTranslucentDepth(FrameContext fc) {
        if (fc.camera == null) return 0;
        CameraSubmersionType sub = fc.camera.getSubmersionType();
        if (sub == CameraSubmersionType.LAVA || sub == CameraSubmersionType.POWDER_SNOW) return 0;
        int srcDepth = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
        if (srcDepth <= 0 || fc.viewport[2] <= 0 || fc.viewport[3] <= 0) return 0;
        ensureInit();
        if (!ensureSnapshots(fc.viewport[2], fc.viewport[3], srcDepth, fc.prevDrawFbo, fc.prevReadFbo)) return 0;
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, transDepthFbo);
        GpuPassProfiler.begin(GpuPassProfiler.Pass.BLITS);
        GL30.glBlitFramebuffer(
            fc.viewport[0], fc.viewport[1], fc.viewport[0] + fc.viewport[2], fc.viewport[1] + fc.viewport[3],
            0, 0, snapW, snapH,
            GL11.GL_DEPTH_BUFFER_BIT,
            GL11.GL_NEAREST
        );
        GpuPassProfiler.end();
        fc.restoreFboAndViewport();
        return transDepthTex;
    }

    public boolean hasOpaqueSnapshot() { return opaqueCaptured && opaqueColorTex != 0 && opaqueDepthTex != 0; }
    public int getOpaqueColorTex()     { return opaqueColorTex; }
    public int getOpaqueDepthTex()     { return opaqueDepthTex; }
    public int getTransDepthTex()      { return transDepthTex; }
    public int getSnapW()              { return snapW; }
    public int getSnapH()              { return snapH; }

    public void destroy() {
        if (waterShader != null) { waterShader.destroy(); waterShader = null; }
        if (opaqueColorTex != 0) { GL11.glDeleteTextures(opaqueColorTex); opaqueColorTex = 0; }
        if (opaqueDepthTex != 0) { GL11.glDeleteTextures(opaqueDepthTex); opaqueDepthTex = 0; }
        if (opaqueFbo != 0)      { GL30.glDeleteFramebuffers(opaqueFbo); opaqueFbo = 0; }
        if (transDepthTex != 0)  { GL11.glDeleteTextures(transDepthTex); transDepthTex = 0; }
        if (transDepthFbo != 0)  { GL30.glDeleteFramebuffers(transDepthFbo); transDepthFbo = 0; }
    }
}