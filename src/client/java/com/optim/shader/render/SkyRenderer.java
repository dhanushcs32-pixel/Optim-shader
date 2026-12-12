package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

public class SkyRenderer {
    private final EndSkyPass endSkyPass = new EndSkyPass();
    private final SkySpectrumController spectrum;
    private SkyShaderProgram shader;
    private final CloudTextures cloudTextures = new CloudTextures();
    private final HeroCloudVolume cumulusHero = new HeroCloudVolume(
        "/assets/optimshader/volumes/cumulus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume congestusHero = new HeroCloudVolume(
        "/assets/optimshader/volumes/congestus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume cumulonimbusHero = new HeroCloudVolume(
        "/assets/optimshader/volumes/cumulonimbus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume stratocumulusHero = new HeroCloudVolume(
        "/assets/optimshader/volumes/stratocumulus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume overcastHero = new HeroCloudVolume(
        "/assets/optimshader/volumes/overcast_pack_128_rgba.bin",
        4,
        true
    );
    private final CloudMap2D midCloudsMap = new CloudMap2D(
        "/assets/optimshader/textures/clouds/mid_clouds_1024_rgba.png"
    );
    private final CloudMap2D highCloudsMap = new CloudMap2D(
        "/assets/optimshader/textures/clouds/high_clouds_1024_rgba.png"
    );
    private final Matrix4f invViewProj = new Matrix4f();
    private final Matrix4f invProjMat = new Matrix4f();
    private final Matrix4f viewNoTrans = new Matrix4f();
    private final Matrix4f viewProjNoTrans = new Matrix4f();
    private final Matrix4f prevViewProjNoTrans = new Matrix4f();
    private final Vector4f sunClipTmp = new Vector4f();

    private final CloudUniforms uniforms = new CloudUniforms();
    private final CloudWeatherSystem weatherSystem = new CloudWeatherSystem();
    private final TerrainShadowPass terrainShadowPass = new TerrainShadowPass();
    private final OptimWaterPass optimWaterPass = new OptimWaterPass();
    private final RadianceWetPass radianceWetPass = new RadianceWetPass();
    private final OptimPostPass optimPostPass = new OptimPostPass();
    private final long startTimeNanos = System.nanoTime();

    // Ping-pong HDR RGBA16F cloud buffers for temporal reprojection (6x cloud quality, zero extra cost)
    private final int[] cloudFbo = new int[2];
    private final int[] cloudTex = new int[2];
    private int cloudW = 0;
    private int cloudH = 0;
    private int cloudPing = 0;
    private int cloudFrameIdx = 0;
    private int lastWrittenCloudTex = 0;
    private float lastMinCloudY = 180.0f;
    private boolean hasPrevCloud = false;
    private int lastSpectrumRev = -1;
    private ClientWorld lastWorld = null;

    private final int[] prevViewport = new int[4];
    private final int[] savedMcTex2D = new int[3];

    private int cachedDepthTexId = -1;
    private boolean cachedDepthValid = false;

    private java.util.concurrent.CompletableFuture<Void> preloadFuture = null;

    public SkyRenderer(SkySpectrumController spectrum) {
        this.spectrum = spectrum;
    }

    public void preloadAsync() {
        if (preloadFuture != null) return;
        preloadFuture = java.util.concurrent.CompletableFuture.allOf(
            java.util.concurrent.CompletableFuture.runAsync(cloudTextures::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(cumulusHero::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(congestusHero::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(cumulonimbusHero::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(stratocumulusHero::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(overcastHero::preloadCpu),
            java.util.concurrent.CompletableFuture.runAsync(() -> { midCloudsMap.preloadCpu(); highCloudsMap.preloadCpu(); })
        );
        endSkyPass.preloadAsync();
    }

    private void ensureInit() {
        if (shader == null) {
            if (preloadFuture != null) {
                try { preloadFuture.join(); } catch (Exception ignored) {}
                preloadFuture = null;
            }
            int initPrevUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            try {
                GL13.glActiveTexture(GL13.GL_TEXTURE8);
            long t0 = System.nanoTime();
            shader = new SkyShaderProgram(
                "/assets/optimshader/shaders/sky_dome.vsh",
                "/assets/optimshader/shaders/sky_dome.fsh"
            );
            long t1 = System.nanoTime();
            cloudTextures.ensureInit();
            long t2 = System.nanoTime();
            cumulusHero.ensureInit();
            congestusHero.ensureInit();
            cumulonimbusHero.ensureInit();
            stratocumulusHero.ensureInit();
            overcastHero.ensureInit();
            long t3 = System.nanoTime();
            midCloudsMap.ensureInit();
            highCloudsMap.ensureInit();
            long t4 = System.nanoTime();
            terrainShadowPass.ensureInit();
            optimWaterPass.ensureInit();
            radianceWetPass.ensureInit();
            optimPostPass.ensureInit();
            long t5 = System.nanoTime();
                System.out.printf("[OPTIM_INIT_PROFILE] sky=%.0fms noise=%.0fms vdbs=%.0fms maps2d=%.0fms passes=%.0fms TOTAL=%.0fms%n",
                    (t1 - t0) * 1e-6, (t2 - t1) * 1e-6, (t3 - t2) * 1e-6, (t4 - t3) * 1e-6, (t5 - t4) * 1e-6, (t5 - t0) * 1e-6);
            } finally {
                GL13.glActiveTexture(initPrevUnit);
                RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            }
        }
    }

    private boolean ensureCloudFbos(int targetW, int targetH, int prevDrawFbo, int prevReadFbo) {
        targetW = Math.max(64, targetW);
        targetH = Math.max(64, targetH);
        if (cloudFbo[0] != 0 && cloudFbo[1] != 0 && cloudW == targetW && cloudH == targetH) {
            return true;
        }

        for (int i = 0; i < 2; i++) {
            if (cloudTex[i] != 0) { GL11.glDeleteTextures(cloudTex[i]); cloudTex[i] = 0; }
            if (cloudFbo[i] != 0) { GL30.glDeleteFramebuffers(cloudFbo[i]); cloudFbo[i] = 0; }
        }

        boolean ok = true;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex8 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            for (int i = 0; i < 2; i++) {
                cloudTex[i] = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, cloudTex[i]);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                    GL11.glTexImage2D(
                        GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F,
                        targetW, targetH, 0,
                        GL11.GL_RGBA, GL30.GL_HALF_FLOAT, (ByteBuffer) null
                    );
                }
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

                cloudFbo[i] = GL30.glGenFramebuffers();
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, cloudFbo[i]);
                GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, cloudTex[i], 0);
                if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    ok = false;
                }
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex8);
            GL13.glActiveTexture(prevActive);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        }

        if (!ok) {
            for (int i = 0; i < 2; i++) {
                if (cloudFbo[i] != 0) { GL30.glDeleteFramebuffers(cloudFbo[i]); cloudFbo[i] = 0; }
                if (cloudTex[i] != 0) { GL11.glDeleteTextures(cloudTex[i]); cloudTex[i] = 0; }
            }
            return false;
        }

        cloudW = targetW;
        cloudH = targetH;
        hasPrevCloud = false;
        return true;
    }

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / Math.max(e1 - e0, 1e-5f));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float srgbToAcesSrgb(float srgb, float exposure) {
        float lin = (float) Math.pow(Math.max(srgb, 0.0f), 2.2) * exposure;
        float num = lin * (2.51f * lin + 0.03f);
        float den = lin * (2.43f * lin + 0.59f) + 0.14f;
        float aces = clamp01(num / Math.max(den, 1e-5f));
        float mapped = aces;
        if (aces > 0.74f) {
            float over = (aces - 0.74f) / 0.26f;
            mapped = 0.74f + 0.215f * (over / (1.0f + 0.85f * over));
        }
        return (float) Math.pow(clamp01(mapped), 1.0 / 2.2);
    }

    private void syncHorizonFog(boolean isStratus) {
        float sd = weatherSystem.stormDarken;
        float nf = uniforms.nightFactor;
        float sf = uniforms.sunsetFactor;
        float df = uniforms.duskFactor;
        float td = uniforms.twilightDark;
        float haze = clamp01(uniforms.hazeDensity > 0.001f ? uniforms.hazeDensity : 0.52f);

        float warmW = clamp01(0.24f * Math.max(sf, df) + 0.18f * (0.45f + 0.55f * Math.max(sf, df)));
        float r = uniforms.skyHorizon.x + (uniforms.skyHorizonWarm.x - uniforms.skyHorizon.x) * warmW;
        float g = uniforms.skyHorizon.y + (uniforms.skyHorizonWarm.y - uniforms.skyHorizon.y) * warmW;
        float b = uniforms.skyHorizon.z + (uniforms.skyHorizonWarm.z - uniforms.skyHorizon.z) * warmW;

        // Apply cool anti-solar fog balance ONLY during the pink/dusk phase
        float pinkFogMask = clamp01(df * (1.0f - nf * 0.90f));
        if (pinkFogMask > 0.005f) {
            float twMul = 1.0f - 0.56f * td;
            float coolR = 0.18f * twMul;
            float coolG = 0.25f * twMul;
            float coolB = 0.44f * twMul;
            float coolBlend = pinkFogMask * 0.58f;
            r += (coolR - r) * coolBlend;
            g += (coolG - g) * coolBlend;
            b += (coolB - b) * coolBlend;
        }

        float dayHumid = (1.0f - sf) * (1.0f - df) * (1.0f - nf) * haze * 0.28f;
        r += (0.84f - r) * dayHumid;
        g += (0.89f - g) * dayHumid;
        b += (0.94f - b) * dayHumid;



        if (isStratus) {
            float mR = 0.68f * (1.0f - nf * 0.88f);
            float mG = 0.73f * (1.0f - nf * 0.88f);
            float mB = 0.78f * (1.0f - nf * 0.84f);
            r += (mR - r) * 0.65f;
            g += (mG - g) * 0.65f;
            b += (mB - b) * 0.65f;
        }

        if (sd > 0.01f) {
            float stormR = 0.22f * (1.0f - nf * 0.88f);
            float stormG = 0.26f * (1.0f - nf * 0.88f);
            float stormB = 0.33f * (1.0f - nf * 0.88f);
            float sMix = clamp01(sd * 0.90f);
            r += (stormR - r) * sMix;
            g += (stormG - g) * sMix;
            b += (stormB - b) * sMix;
        }

        float exposure = 0.94f + (1.04f - 0.94f) * nf;
        spectrum.activeFogColor.set(
            srgbToAcesSrgb(r, exposure),
            srgbToAcesSrgb(g, exposure),
            srgbToAcesSrgb(b, exposure)
        );
        // Time-of-day & storm-synced physical underwater fog (deep ocean teal by day -> abyssal navy at night)
        float uwScale = (0.022f + 0.978f * (1.0f - Math.max(nf * 0.96f, td * 0.80f))) * (1.0f - 0.62f * sd);
        float uwLinR = (0.011f + (0.026f - 0.011f) * sf + (0.024f - 0.011f) * df * 0.55f) * uwScale;
        float uwLinG = (0.064f + (0.042f - 0.064f) * sf + (0.026f - 0.064f) * df * 0.55f) * uwScale;
        float uwLinB = (0.092f + (0.066f - 0.092f) * sf + (0.058f - 0.092f) * df * 0.55f) * uwScale;
        spectrum.activeUnderwaterFogColor.set(
            (float) Math.pow(clamp01(uwLinR), 1.0 / 2.2),
            (float) Math.pow(clamp01(uwLinG), 1.0 / 2.2),
            (float) Math.pow(clamp01(uwLinB), 1.0 / 2.2)
        );
        spectrum.activeNightFactor = nf;
        spectrum.activeTwilightDark = td;
        spectrum.activeSunsetFactor = sf;
        spectrum.activeDuskFactor = df;
        spectrum.fogColorReady = true;
    }

    public void render(WorldRenderContext ctx) {
        ensureInit();

        if (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.END) {
            uniforms.resetForNonOverworld();
            int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

            int sceneDepthTex = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
            if (sceneDepthTex != cachedDepthTexId) {
                cachedDepthTexId = sceneDepthTex;
                cachedDepthValid = (sceneDepthTex > 0) && GL11.glIsTexture(sceneDepthTex);
            }
            boolean useSceneDepth = cachedDepthValid && prevViewport[0] == 0 && prevViewport[1] == 0;
            for (int u = 0; u < 3; u++) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                savedMcTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            }
            if (useSceneDepth) {
                RenderSystem.depthMask(false);
                RenderSystem.disableCull();
                RenderSystem.disableBlend();

                terrainShadowPass.renderAoOnlyOffscreen(
                    spectrum,
                    ctx.projectionMatrix(),
                    ctx.positionMatrix(),
                    sceneDepthTex, prevViewport[2], prevViewport[3],
                    prevDrawFbo, prevReadFbo, true
                );

                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
                terrainShadowPass.compositeOntoTerrain();
            }

            // Render 360-degree Carina Nebula & Cosmic Cliffs sky dome on sky pixels (depth == 1.0)
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
            GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
            float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
            endSkyPass.render(ctx.projectionMatrix(), ctx.positionMatrix(), elapsedSec);

            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            for (int u = 2; u >= 0; u--) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedMcTex2D[u]);
            }
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            RenderSystem.depthMask(true);
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            RenderSystem.enableCull();
            BufferRenderer.resetCurrentVertexBuffer();
            GlStateManager._glUseProgram(0);
            return;
        }

        if (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.NETHER) {
            uniforms.resetForNonOverworld();
            int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

            int sceneDepthTex = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
            if (sceneDepthTex != cachedDepthTexId) {
                cachedDepthTexId = sceneDepthTex;
                cachedDepthValid = (sceneDepthTex > 0) && GL11.glIsTexture(sceneDepthTex);
            }
            boolean useSceneDepth = cachedDepthValid && prevViewport[0] == 0 && prevViewport[1] == 0;
            if (useSceneDepth) {
                for (int u = 0; u < 3; u++) {
                    GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                    savedMcTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                }
                RenderSystem.depthMask(false);
                RenderSystem.disableCull();
                RenderSystem.disableBlend();

                terrainShadowPass.renderNetherOffscreen(
                    spectrum,
                    ctx.projectionMatrix(),
                    ctx.positionMatrix(),
                    sceneDepthTex, prevViewport[2], prevViewport[3],
                    prevDrawFbo, prevReadFbo
                );

                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);
                terrainShadowPass.compositeOntoTerrain();

                GL13.glActiveTexture(GL13.GL_TEXTURE8);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
                for (int u = 2; u >= 0; u--) {
                    GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedMcTex2D[u]);
                }
                RenderSystem.activeTexture(GL13.GL_TEXTURE0);
                RenderSystem.depthMask(true);
                RenderSystem.depthFunc(GL11.GL_LEQUAL);
                RenderSystem.enableCull();
                BufferRenderer.resetCurrentVertexBuffer();
                GlStateManager._glUseProgram(0);
            }
            return;
        }

        if (ctx.world() != lastWorld) {
            lastWorld = ctx.world();
            spectrum.randomizeCloudLayout();
            hasPrevCloud = false;
        }
        if (spectrum.spectrumRevision != lastSpectrumRev) {
            lastSpectrumRev = spectrum.spectrumRevision;
            hasPrevCloud = false;
        }

        viewNoTrans.set(ctx.positionMatrix());
        viewNoTrans.m30(0f).m31(0f).m32(0f);
        viewProjNoTrans.set(ctx.projectionMatrix()).mul(viewNoTrans);
        invViewProj.set(viewProjNoTrans).invert();
        invProjMat.set(ctx.projectionMatrix()).invert();

        float minCloudY = 9999.0f;
        if (spectrum.cloudGenus == SkySpectrumController.GENUS_AUTO || spectrum.cloudGenus == 2) {
            if (weatherSystem.lowGenus >= 0 && weatherSystem.lowGenus <= 5) {
                minCloudY = Math.min(minCloudY, weatherSystem.lowAlt - 12.0f);
            }
            if (weatherSystem.frontStrength > 0.01f || weatherSystem.rainMorph > 0.01f) {
                minCloudY = Math.min(minCloudY, 162.0f);
            }
            if (weatherSystem.supercellActive > 0.01f) {
                minCloudY = Math.min(minCloudY, weatherSystem.supercellY);
            }
        } else if (spectrum.cloudGenus <= 5) {
            minCloudY = spectrum.cloudAltLow - 12.0f;
        } else {
            minCloudY = 640.0f;
        }
        lastMinCloudY = minCloudY;

        Vec3d cam = ctx.camera().getPos();
        float camX = (float) cam.x;
        float camY = (float) cam.y;
        float camZ = (float) cam.z;
        float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
        spectrum.apply(uniforms, ctx.world());
        weatherSystem.update(
            ctx.world(),
            ctx.tickCounter().getTickDelta(false),
            spectrum,
            camX,
            camZ,
            ctx.camera().getYaw()
        );

        uniforms.lowGenus         = weatherSystem.lowGenus;
        uniforms.lowAlt           = weatherSystem.lowAlt;
        uniforms.lowCov           = weatherSystem.lowCov;
        uniforms.midGenus         = weatherSystem.midGenus;
        uniforms.midAlt           = weatherSystem.midAlt;
        uniforms.midOp            = weatherSystem.midOp;
        uniforms.highGenus        = weatherSystem.highGenus;
        uniforms.highAlt          = weatherSystem.highAlt;
        uniforms.highOp           = weatherSystem.highOp;
        uniforms.stormDarken      = weatherSystem.stormDarken;
        uniforms.frontLead        = weatherSystem.frontLead;
        uniforms.frontStrength    = weatherSystem.frontStrength;
        uniforms.frontThunder     = weatherSystem.frontThunder;
        uniforms.rainMorph        = weatherSystem.rainMorph;
        uniforms.terrainWetness   = weatherSystem.terrainWetness;
        uniforms.supercellActive  = weatherSystem.supercellActive;
        uniforms.supercellPos.set(weatherSystem.supercellX, weatherSystem.supercellY, weatherSystem.supercellZ);
        uniforms.supercellVariant = weatherSystem.supercellVariant;
        uniforms.syncPrecompute(elapsedSec);



        boolean isStratus = (spectrum.cloudGenus == 4)
            || (spectrum.cloudGenus == SkySpectrumController.GENUS_AUTO
                && weatherSystem.lowGenus == 4
                && weatherSystem.frontStrength < 0.25f
                && weatherSystem.rainMorph < 0.20f);
        syncHorizonFog(isStratus);

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

        float resScale = spectrum.getCloudResScale();
        boolean useOffscreen = ensureCloudFbos((int) (prevViewport[2] * resScale), (int) (prevViewport[3] * resScale), prevDrawFbo, prevReadFbo);

        int sceneDepthTex = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
        if (sceneDepthTex != cachedDepthTexId) {
            cachedDepthTexId = sceneDepthTex;
            cachedDepthValid = (sceneDepthTex > 0) && GL11.glIsTexture(sceneDepthTex);
        }
        boolean useSceneDepth = cachedDepthValid && prevViewport[0] == 0 && prevViewport[1] == 0;

        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        for (int u = 0; u < 3; u++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            savedMcTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }

        cloudTextures.bind(0, 2);
        int activeLowBind = (spectrum.cloudGenus == SkySpectrumController.GENUS_AUTO || spectrum.cloudGenus == 2)
            ? weatherSystem.lowGenus : spectrum.cloudGenus;
        switch (activeLowBind) {
            case 1 -> congestusHero.bind(3);
            case 3 -> stratocumulusHero.bind(3);
            case 4, 5 -> overcastHero.bind(3);
            default -> cumulusHero.bind(3);
        }
        midCloudsMap.bind(4);
        highCloudsMap.bind(5);
        cumulonimbusHero.bind(6);
        overcastHero.bind(7);

        if (useSceneDepth) {
            terrainShadowPass.renderOffscreen(
                ctx.world(), uniforms, spectrum,
                ctx.projectionMatrix(), ctx.positionMatrix(),
                camX, camY, camZ,
                sceneDepthTex, prevViewport[2], prevViewport[3],
                prevDrawFbo, prevReadFbo
            );
        }

        // Bind conservative 32^3 Chebyshev 3D SDFs on units 9 & 10 (after terrainShadowPass finishes with unit 9)
        switch (activeLowBind) {
            case 1 -> congestusHero.bindSdf(9);
            case 3 -> stratocumulusHero.bindSdf(9);
            default -> cumulusHero.bindSdf(9);
        }
        cumulonimbusHero.bindSdf(10);

        int writeCloudIdx = cloudPing;
        int readCloudIdx  = 1 - cloudPing;

        if (useOffscreen) {
            shader.bind();
            shader.setUniform1i("uCloudWeatherMap", 0);
            shader.setUniform1i("uSceneDepthTex", 1);
            shader.setUniform1i("uCloudDetail3D", 2);
            shader.setUniform1i("uCumulusHero3D", 3);
            shader.setUniform1i("uMidClouds2D", 4);
            shader.setUniform1i("uHighClouds2D", 5);
            shader.setUniform1i("uStormHero3D", 6);
            shader.setUniform1i("uOvercastHero3D", 7);
            shader.setUniform1i("uCloudBuffer2D", 8);
            shader.setUniform1i("uCumulusSdf3D", 9);
            shader.setUniform1i("uStormSdf3D", 10);
            shader.setUniformMatrix4f("uInvViewProj", invViewProj);
            shader.setUniformMatrix4f("uInvProj", invProjMat);
            shader.setUniform1f("uMinCloudY", minCloudY);
            shader.setUniform1f("uTerrainWetness", uniforms.terrainWetness);
            shader.setUniformMatrix4f("uPrevViewProjNoTrans", prevViewProjNoTrans);
            shader.setUniform1i("uHasPrevCloud", hasPrevCloud ? 1 : 0);
            shader.setUniform1i("uCloudFrameIdx", cloudFrameIdx);
            uniforms.upload(shader, camX, camY, camZ);

            // Bind PREVIOUS frame's cloud texture on unit 8 while writing CURRENT to cloudFbo[writeCloudIdx]
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasPrevCloud ? cloudTex[readCloudIdx] : 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, useSceneDepth ? sceneDepthTex : 0);

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, cloudFbo[writeCloudIdx]);
            GL11.glViewport(0, 0, cloudW, cloudH);
            RenderSystem.disableDepthTest();
            shader.setUniform1i("uHasSceneDepth", useSceneDepth ? 1 : 0);
            shader.setUniform1i("uRenderPass", 0);
            shader.setUniform3f("uViewportSize", (float) cloudW, (float) cloudH, 0.0f);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            shader.unbind();

            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        }

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);

        if (useSceneDepth) {
            terrainShadowPass.compositeOntoTerrain();
        }

        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        shader.bind();
        if (useOffscreen) {
            // All 42 sky/cloud uniforms & samplers persist from Pass 0; update only Pass 1 state!
            shader.setUniform1i("uHasPrevCloud", 0);
            shader.setUniform1i("uHasSceneDepth", 0);
            shader.setUniform3f("uViewportSize", (float) prevViewport[2], (float) prevViewport[3], 0.0f);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, cloudTex[writeCloudIdx]);
            shader.setUniform1i("uRenderPass", 1);
            lastWrittenCloudTex = cloudTex[writeCloudIdx];
            cloudPing = 1 - cloudPing;
            cloudFrameIdx++;
            prevViewProjNoTrans.set(viewProjNoTrans);
            hasPrevCloud = true;
        } else {
            shader.setUniform1i("uCloudWeatherMap", 0);
            shader.setUniform1i("uSceneDepthTex", 1);
            shader.setUniform1i("uCloudDetail3D", 2);
            shader.setUniform1i("uCumulusHero3D", 3);
            shader.setUniform1i("uMidClouds2D", 4);
            shader.setUniform1i("uHighClouds2D", 5);
            shader.setUniform1i("uStormHero3D", 6);
            shader.setUniform1i("uOvercastHero3D", 7);
            shader.setUniform1i("uCloudBuffer2D", 8);
            shader.setUniform1i("uCumulusSdf3D", 9);
            shader.setUniform1i("uStormSdf3D", 10);
            shader.setUniformMatrix4f("uInvViewProj", invViewProj);
            shader.setUniformMatrix4f("uInvProj", invProjMat);
            shader.setUniform1f("uMinCloudY", minCloudY);
            shader.setUniform1f("uTerrainWetness", uniforms.terrainWetness);
            shader.setUniformMatrix4f("uPrevViewProjNoTrans", prevViewProjNoTrans);
            shader.setUniform1i("uHasPrevCloud", 0);
            shader.setUniform1i("uCloudFrameIdx", cloudFrameIdx);
            uniforms.upload(shader, camX, camY, camZ);
            shader.setUniform1i("uHasSceneDepth", 0);
            shader.setUniform3f("uViewportSize", (float) prevViewport[2], (float) prevViewport[3], 0.0f);
            shader.setUniform1i("uRenderPass", 2);
            lastWrittenCloudTex = 0;
            hasPrevCloud = false;
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        shader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE10);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE7);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE6);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE5);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        for (int u = 2; u >= 0; u--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedMcTex2D[u]);
        }
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);

        RenderSystem.depthMask(true);
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.enableCull();
        BufferRenderer.resetCurrentVertexBuffer();
        GlStateManager._glUseProgram(0);
    }

    public void onAfterEntities(WorldRenderContext ctx) {
        if (shader == null) return;
        boolean isNether = (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.NETHER);
        boolean isEnd    = (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.END);
        optimWaterPass.captureOpaqueSnapshot(spectrum, ctx.camera(), isNether || isEnd);
        optimPostPass.updateLights(ctx.world(), ctx.camera());
        float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
        radianceWetPass.renderAfterEntities(
            ctx.world(),
            ctx.camera(),
            uniforms,
            spectrum,
            terrainShadowPass,
            optimWaterPass,
            cloudTextures,
            midCloudsMap,
            highCloudsMap,
            ctx.projectionMatrix(),
            ctx.positionMatrix(),
            elapsedSec,
            (isNether || isEnd) ? 0 : lastWrittenCloudTex,
            (isNether || isEnd) ? 9999.0f : lastMinCloudY
        );
        if (!isNether && !isEnd && radianceWetPass.didCompositeLastFrame() && optimWaterPass.isReadyToRender(spectrum, ctx.camera())) {
            optimWaterPass.captureLitOpaqueColor();
        }
    }

    public void onAfterTranslucent(WorldRenderContext ctx) {
        if (shader == null) return;
        boolean isNether = (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.NETHER);
        boolean isEnd    = (ctx.world() != null && ctx.world().getRegistryKey() == net.minecraft.world.World.END);
        boolean isOverworld = !isNether && !isEnd;
        if (isOverworld && optimWaterPass.isReadyToRender(spectrum, ctx.camera())) {
            float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
            optimWaterPass.renderWaterPass(
                ctx.world(),
                ctx.camera(),
                uniforms,
                spectrum,
                terrainShadowPass,
                cloudTextures,
                midCloudsMap,
                highCloudsMap,
                ctx.projectionMatrix(),
                ctx.positionMatrix(),
                elapsedSec
            );
        }
        int postDepthTex = (isOverworld && optimWaterPass.isReadyToRender(spectrum, ctx.camera()))
            ? optimWaterPass.getTransDepthTex()
            : (optimWaterPass.hasOpaqueSnapshot() ? optimWaterPass.getOpaqueDepthTex() : 0);
        optimPostPass.renderPostPass(
            ctx.camera(),
            uniforms,
            ctx.projectionMatrix(),
            ctx.positionMatrix(),
            postDepthTex,
            isNether,
            isEnd
        );
    }
}