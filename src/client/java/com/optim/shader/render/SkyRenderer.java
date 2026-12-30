package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

public class SkyRenderer {
    private final EndSkyPass endSkyPass = new EndSkyPass();
    private final SkySpectrumController spectrum;
    private SkyShaderProgram shader;
    private final CloudTextures cloudTextures = new CloudTextures();
    private final HeroCloudVolume cumulusHero = new HeroCloudVolume("/assets/optimshader/volumes/cumulus_pack_128_rgba.bin", 4);
    private final HeroCloudVolume congestusHero = new HeroCloudVolume("/assets/optimshader/volumes/congestus_pack_128_rgba.bin", 4);
    private final HeroCloudVolume cumulonimbusHero = new HeroCloudVolume("/assets/optimshader/volumes/cumulonimbus_pack_128_rgba.bin", 4);
    private final HeroCloudVolume stratocumulusHero = new HeroCloudVolume("/assets/optimshader/volumes/stratocumulus_pack_128_rgba.bin", 4);
    private final HeroCloudVolume overcastHero = new HeroCloudVolume("/assets/optimshader/volumes/overcast_pack_128_rgba.bin", 4, true);
    private final CloudMap2D midCloudsMap = new CloudMap2D("/assets/optimshader/textures/clouds/mid_clouds_1024_rgba.png");
    private final CloudMap2D highCloudsMap = new CloudMap2D("/assets/optimshader/textures/clouds/high_clouds_1024_rgba.png");

    private final FrameContext frameCtx = new FrameContext();
    private final Matrix4f prevViewProjNoTrans = new Matrix4f();

    private final CloudUniforms uniforms = new CloudUniforms();
    private final CloudWeatherSystem weatherSystem = new CloudWeatherSystem();
    private final WorldSurfaceMap worldSurfaceMap = new WorldSurfaceMap();
    private final TerrainShadowPass terrainShadowPass = new TerrainShadowPass();
    private final OptimWaterPass optimWaterPass = new OptimWaterPass();
    private final RadianceWetPass radianceWetPass = new RadianceWetPass();
    private final OptimPostPass optimPostPass = new OptimPostPass();
    private long lastFrameNanos = 0L;
    private double simTimeSec = 0.0;
    private float lastOverworldCamX = Float.NaN, lastOverworldCamY = Float.NaN, lastOverworldCamZ = Float.NaN;
    private float lastCloudCamX = Float.NaN, lastCloudCamY = Float.NaN, lastCloudCamZ = Float.NaN;
    private boolean commonInitialized = false;
    private boolean pausedThisFrame = false;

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
    private Object lastSessionToken = null;

    private int cachedDepthTexId = -1;
    private boolean cachedDepthValid = false;
    private java.util.concurrent.CompletableFuture<Void> cloudTexPreloadFuture = null;
    private java.util.concurrent.CompletableFuture<Void> overworldPreloadFuture = null;

    public SkyRenderer(SkySpectrumController spectrum) {
        this.spectrum = spectrum;
    }

    public void preloadAsync() {
        if (cloudTexPreloadFuture == null) {
            cloudTexPreloadFuture = java.util.concurrent.CompletableFuture.runAsync(cloudTextures::preloadCpu);
        }
        if (overworldPreloadFuture == null) {
            overworldPreloadFuture = java.util.concurrent.CompletableFuture.allOf(
                java.util.concurrent.CompletableFuture.runAsync(cumulusHero::preloadCpu),
                java.util.concurrent.CompletableFuture.runAsync(congestusHero::preloadCpu),
                java.util.concurrent.CompletableFuture.runAsync(cumulonimbusHero::preloadCpu),
                java.util.concurrent.CompletableFuture.runAsync(stratocumulusHero::preloadCpu),
                java.util.concurrent.CompletableFuture.runAsync(overcastHero::preloadCpu),
                java.util.concurrent.CompletableFuture.runAsync(() -> { midCloudsMap.preloadCpu(); highCloudsMap.preloadCpu(); })
            );
        }
    }

    private float advanceSimTime() {
        long now = System.nanoTime();
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean paused = (mc != null && mc.isPaused());
        pausedThisFrame = paused;
        if (!paused && lastFrameNanos != 0L) {
            double dt = Math.min((now - lastFrameNanos) * 1e-9, 0.25);
            simTimeSec += dt;
            if (simTimeSec > 86400.0) simTimeSec -= 86400.0;
        }
        lastFrameNanos = now;
        return (float) simTimeSec;
    }

    private void ensureCommonInit() {
        if (commonInitialized) return;
        if (cloudTexPreloadFuture != null) {
            try { cloudTexPreloadFuture.join(); } catch (Exception ignored) {}
            cloudTexPreloadFuture = null;
        }
        int initPrevUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            cloudTextures.ensureInit();
            terrainShadowPass.ensureInit();
            optimWaterPass.ensureInit();
            radianceWetPass.ensureInit();
            optimPostPass.ensureInit();
            OptimConfig.initIfNeeded(spectrum);
            commonInitialized = true;
        } finally {
            GL13.glActiveTexture(initPrevUnit);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void ensureOverworldInit() {
        if (shader != null) return;
        if (overworldPreloadFuture != null) {
            try { overworldPreloadFuture.join(); } catch (Exception ignored) {}
            overworldPreloadFuture = null;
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
            cumulusHero.ensureInit();
            congestusHero.ensureInit();
            cumulonimbusHero.ensureInit();
            stratocumulusHero.ensureInit();
            overcastHero.ensureInit();
            long t2 = System.nanoTime();
            midCloudsMap.ensureInit();
            highCloudsMap.ensureInit();
            worldSurfaceMap.ensureInit();
            long t3 = System.nanoTime();
            System.out.printf("[OPTIM_INIT_PROFILE] sky=%.0fms vdbs=%.0fms maps2d=%.0fms TOTAL=%.0fms%n",
                (t1 - t0) * 1e-6, (t2 - t1) * 1e-6, (t3 - t2) * 1e-6, (t3 - t0) * 1e-6);
        } finally {
            GL13.glActiveTexture(initPrevUnit);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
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
        for (int i = 0; i < 2; i++) {
            cloudTex[i] = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL30.GL_HALF_FLOAT, targetW, targetH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
            cloudFbo[i] = GlUtils.createColorFbo(cloudTex[i]);
            if (cloudFbo[i] == 0) ok = false;
        }
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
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

    private static float clamp01(float v) { return Math.max(0.0f, Math.min(1.0f, v)); }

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

    private void syncHorizonFog(float stratusMist) {
        float sd = Math.max(weatherSystem.stormDarken, weatherSystem.rainMorph);
        float nf = uniforms.nightFactor;
        float sf = uniforms.sunsetFactor;
        float df = uniforms.duskFactor;
        float td = uniforms.twilightDark;
        float haze = clamp01(uniforms.hazeDensity > 0.001f ? uniforms.hazeDensity : 0.52f);

        float warmW = clamp01(0.24f * Math.max(sf, df) + 0.18f * (0.45f + 0.55f * Math.max(sf, df)));
        float r = uniforms.skyHorizon.x + (uniforms.skyHorizonWarm.x - uniforms.skyHorizon.x) * warmW;
        float g = uniforms.skyHorizon.y + (uniforms.skyHorizonWarm.y - uniforms.skyHorizon.y) * warmW;
        float b = uniforms.skyHorizon.z + (uniforms.skyHorizonWarm.z - uniforms.skyHorizon.z) * warmW;

        float pinkFogMask = clamp01(df * (1.0f - nf * 0.90f));
        if (pinkFogMask > 0.005f) {
            float twMul = 1.0f - 0.58f * td;
            float coolBlend = pinkFogMask * 0.72f;
            r += (0.16f * twMul - r) * coolBlend;
            g += (0.22f * twMul - g) * coolBlend;
            b += (0.39f * twMul - b) * coolBlend;
        }
        float dayHumid = (1.0f - sf) * (1.0f - df) * (1.0f - nf) * (1.0f - sd) * haze * 0.26f;
        r += (0.84f - r) * dayHumid;
        g += (0.89f - g) * dayHumid;
        b += (0.94f - b) * dayHumid;
        if (stratusMist > 0.005f) {
            float stTwi = 1.0f - 0.28f * td * (1.0f - nf * 0.70f);
            float mR = 0.64f * (1.0f - nf * 0.88f) * stTwi;
            float mG = 0.69f * (1.0f - nf * 0.88f) * stTwi;
            float mB = 0.75f * (1.0f - nf * 0.88f) * stTwi;
            float stW = 0.65f * stratusMist;
            r += (mR - r) * stW;
            g += (mG - g) * stW;
            b += (mB - b) * stW;
        }
        if (sd > 0.01f) {
            float warmTint = Math.max(sf, df) * (1.0f - nf * 0.90f);
            float stormR = (0.28f + 0.055f * warmTint) * (1.0f - nf * 0.88f);
            float stormG = (0.32f + 0.008f * warmTint) * (1.0f - nf * 0.88f);
            float stormB = (0.40f + 0.020f * df * (1.0f - nf * 0.90f)) * (1.0f - nf * 0.88f);
            float sT = clamp01(sd / 0.78f);
            float sMix = sT * sT * (3.0f - 2.0f * sT);
            r += (stormR - r) * sMix;
            g += (stormG - g) * sMix;
            b += (stormB - b) * sMix;
        }
        float lf = uniforms.lightningFlash;
        if (lf > 0.005f) {
            r += (0.70f - r) * lf * 0.42f;
            g += (0.78f - g) * lf * 0.46f;
            b += (0.96f - b) * lf * 0.54f;
        }
        float exposure = 0.94f + (1.04f - 0.94f) * nf;
        spectrum.activeFogColor.set(
            srgbToAcesSrgb(r, exposure),
            srgbToAcesSrgb(g, exposure),
            srgbToAcesSrgb(b, exposure)
        );
        spectrum.activeLightningFlash = lf;
        spectrum.activeRainStrength = uniforms.rainMorph;
        float uwOvercast = clamp01(Math.max(sd, stratusMist * 0.78f));
        float uwScale = (0.024f + 0.976f * (1.0f - Math.max(nf * 0.96f, td * 0.80f))) * (1.0f - 0.48f * sd);
        float uwBaseR = 0.005f + (0.028f - 0.005f) * sf + (0.022f - 0.005f) * df * 0.55f;
        float uwBaseG = 0.058f + (0.044f - 0.058f) * sf + (0.028f - 0.058f) * df * 0.55f;
        float uwBaseB = 0.098f + (0.064f - 0.098f) * sf + (0.054f - 0.098f) * df * 0.55f;
        float uwLinR = (uwBaseR + (0.022f - uwBaseR) * uwOvercast * 0.78f) * uwScale;
        float uwLinG = (uwBaseG + (0.048f - uwBaseG) * uwOvercast * 0.78f) * uwScale;
        float uwLinB = (uwBaseB + (0.058f - uwBaseB) * uwOvercast * 0.78f) * uwScale;
        spectrum.activeUnderwaterFogColor.set(
            (float) Math.pow(clamp01(uwLinR), 1.0 / 2.2),
            (float) Math.pow(clamp01(uwLinG), 1.0 / 2.2),
            (float) Math.pow(clamp01(uwLinB), 1.0 / 2.2)
        );
        spectrum.activeNightFactor = nf;
        spectrum.activeTwilightDark = td;
        spectrum.activeSunsetFactor = sf;
        spectrum.activeDuskFactor = df;
        spectrum.activeVanillaNight = uniforms.mcVanillaNight;
        spectrum.fogColorReady = true;
    }

    private boolean overworldStatePrepared = false;
    private final java.util.ArrayList<net.minecraft.entity.LightningEntity> frameLightning = new java.util.ArrayList<>(4);
    private final java.util.ArrayList<net.minecraft.entity.decoration.EndCrystalEntity> frameEndCrystals = new java.util.ArrayList<>(12);
    private final java.util.ArrayList<net.minecraft.entity.Entity> frameWakeEntities = new java.util.ArrayList<>(16);
    private boolean entitiesCollectedThisFrame = false;
    private ClientWorld lastEntityWorld = null;

    private void collectFrameEntities(ClientWorld world) {
        if (entitiesCollectedThisFrame && world == lastEntityWorld) return;
        entitiesCollectedThisFrame = true;
        lastEntityWorld = world;
        frameLightning.clear();
        frameEndCrystals.clear();
        frameWakeEntities.clear();
        if (world == null) return;
        var key = world.getRegistryKey();
        boolean collectCrystals = (key == net.minecraft.world.World.END);
        boolean collectWakes = (key == net.minecraft.world.World.OVERWORLD && spectrum.waterMode != 2);
        for (net.minecraft.entity.Entity e : world.getEntities()) {
            if (e instanceof net.minecraft.entity.LightningEntity le) {
                frameLightning.add(le);
            } else if (collectCrystals && e instanceof net.minecraft.entity.decoration.EndCrystalEntity ec) {
                frameEndCrystals.add(ec);
            }
            if (collectWakes && (e instanceof net.minecraft.entity.vehicle.BoatEntity || e.isTouchingWater())) {
                frameWakeEntities.add(e);
            }
        }
    }

    private void clearFrameEntities() {
        entitiesCollectedThisFrame = false;
        lastEntityWorld = null;
        frameLightning.clear();
        frameEndCrystals.clear();
        frameWakeEntities.clear();
    }

    public void prepareOverworldFog(ClientWorld world, net.minecraft.client.render.Camera camera, float tickDelta) {
        if (world == null || camera == null) return;
        entitiesCollectedThisFrame = false;
        net.minecraft.util.math.Vec3d p = camera.getPos();
        updateOverworldState(world, (float) p.x, (float) p.y, (float) p.z, camera.getYaw(), tickDelta);
        overworldStatePrepared = true;
    }

    private void updateOverworldState(ClientWorld world, float camX, float camY, float camZ, float camYaw, float tickDelta) {
        MinecraftClient mcSess = MinecraftClient.getInstance();
        Object session = (mcSess != null) ? mcSess.getNetworkHandler() : null;
        if (session != lastSessionToken) {
            lastSessionToken = session;
            spectrum.onNewSession();
            hasPrevCloud = false;
        }
        collectFrameEntities(world);
        spectrum.apply(uniforms, world);
        weatherSystem.update(world, tickDelta, spectrum, camX, camY, camZ, camYaw, frameLightning);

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
        uniforms.naturalWetness   = weatherSystem.naturalWetness;
        uniforms.lightningFlash   = weatherSystem.lightningFlash;
        uniforms.lightningBoltVis = weatherSystem.lightningBoltVis;
        uniforms.lightningSeed    = weatherSystem.lightningSeed;
        uniforms.lightningDir.set(weatherSystem.lightningDirX, weatherSystem.lightningDirY, weatherSystem.lightningDirZ).normalize();
        uniforms.supercellActive  = weatherSystem.supercellActive;
        uniforms.supercellPos.set(weatherSystem.supercellX, weatherSystem.supercellY, weatherSystem.supercellZ);
        uniforms.supercellVariant = weatherSystem.supercellVariant;
        float stratusMist = 0.0f;
        if (spectrum.cloudGenus == 4) {
            stratusMist = 1.0f;
        } else if (spectrum.cloudGenus == SkySpectrumController.GENUS_AUTO && weatherSystem.lowGenus == 4) {
            float fFront = 1.0f - clamp01((weatherSystem.frontStrength - 0.12f) / 0.26f);
            float fRain  = 1.0f - clamp01((weatherSystem.rainMorph - 0.08f) / 0.24f);
            fFront = fFront * fFront * (3.0f - 2.0f * fFront);
            fRain  = fRain * fRain * (3.0f - 2.0f * fRain);
            stratusMist = fFront * fRain;
        }
        uniforms.stratusMist = stratusMist;
        syncHorizonFog(stratusMist);
    }

    private boolean isSceneDepthValid(int sceneDepthTex) {
        if (sceneDepthTex != cachedDepthTexId) {
            cachedDepthTexId = sceneDepthTex;
            cachedDepthValid = (sceneDepthTex > 0) && GL11.glIsTexture(sceneDepthTex);
        }
        return cachedDepthValid && frameCtx.viewport[0] == 0 && frameCtx.viewport[1] == 0;
    }

    public void render(WorldRenderContext ctx) {
        ensureCommonInit();
        float elapsedSec = advanceSimTime();
        frameCtx.begin(ctx, elapsedSec);
        try {
            int sceneDepthTex = MinecraftClient.getInstance().getFramebuffer().getDepthAttachment();
            boolean useSceneDepth = isSceneDepthValid(sceneDepthTex);
            boolean isSubmerged = (frameCtx.camera != null && frameCtx.camera.getSubmersionType() != net.minecraft.block.enums.CameraSubmersionType.NONE);
            if (frameCtx.isEnd || frameCtx.isNether || !overworldStatePrepared) {
                entitiesCollectedThisFrame = false;
            }
            if (frameCtx.isEnd) {
                overworldStatePrepared = false;
                lastOverworldCamX = Float.NaN;
                uniforms.resetForNonOverworld();
                spectrum.onNonOverworldFrame();
                if (useSceneDepth) {
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.disableBlend();
                    terrainShadowPass.renderAoOnlyOffscreen(frameCtx, spectrum, sceneDepthTex, true);
                    frameCtx.restoreFboAndViewport();
                    if (isSubmerged) terrainShadowPass.compositeOntoTerrain();
                }
                frameCtx.restoreFboAndViewport();
                GpuPassProfiler.begin(GpuPassProfiler.Pass.SKY_P1);
                endSkyPass.render(frameCtx);
                GpuPassProfiler.end();
                GL13.glActiveTexture(GL13.GL_TEXTURE8);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
                return;
            }
            if (frameCtx.isNether) {
                overworldStatePrepared = false;
                lastOverworldCamX = Float.NaN;
                uniforms.resetForNonOverworld();
                spectrum.onNonOverworldFrame();
                if (useSceneDepth) {
                    RenderSystem.depthMask(false);
                    RenderSystem.disableCull();
                    RenderSystem.disableBlend();
                    terrainShadowPass.renderNetherOffscreen(frameCtx, spectrum, sceneDepthTex);
                    frameCtx.restoreFboAndViewport();
                    if (isSubmerged) terrainShadowPass.compositeOntoTerrain();
                    GL13.glActiveTexture(GL13.GL_TEXTURE8);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
                }
                return;
            }

            ensureOverworldInit();
            if (frameCtx.world != lastWorld) {
                lastWorld = frameCtx.world;
                lastOverworldCamX = Float.NaN;
                hasPrevCloud = false;
            }
            if (!Float.isNaN(lastOverworldCamX)) {
                float tdx = frameCtx.camX - lastOverworldCamX;
                float tdy = frameCtx.camY - lastOverworldCamY;
                float tdz = frameCtx.camZ - lastOverworldCamZ;
                if (tdx * tdx + tdy * tdy + tdz * tdz > 256.0f) {
                    hasPrevCloud = false;
                }
            }
            lastOverworldCamX = frameCtx.camX;
            lastOverworldCamY = frameCtx.camY;
            lastOverworldCamZ = frameCtx.camZ;
            if (spectrum.spectrumRevision != lastSpectrumRev) {
                lastSpectrumRev = spectrum.spectrumRevision;
                hasPrevCloud = false;
            }

            if (!overworldStatePrepared) {
                float yaw = (frameCtx.camera != null) ? frameCtx.camera.getYaw() : 0.0f;
                updateOverworldState(frameCtx.world, frameCtx.camX, frameCtx.camY, frameCtx.camZ, yaw, ctx.tickCounter().getTickDelta(false));
            }
            overworldStatePrepared = false;
            float minCloudY = lastMinCloudY;
            uniforms.syncPrecompute(elapsedSec);

            float resScale = spectrum.getCloudResScale();
            boolean useOffscreen = ensureCloudFbos(
                (int) (frameCtx.viewport[2] * resScale),
                (int) (frameCtx.viewport[3] * resScale),
                frameCtx.prevDrawFbo,
                frameCtx.prevReadFbo
            );

            RenderSystem.depthMask(false);
            RenderSystem.disableCull();
            RenderSystem.disableBlend();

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

            boolean needSurfaceMap = (spectrum.terrainFxMode != 2) || (spectrum.giMode != 0) || (spectrum.waterMode != 2)
                || (uniforms.terrainWetness > 0.015f) || (uniforms.hazeDensity > 0.005f) || (uniforms.manualSpectrum > 0.01f)
                || (OptimPostPass.activePointLightCount > 0)
                || (Math.max(uniforms.sunsetFactor, uniforms.duskFactor) > 0.02f && uniforms.nightFactor < 0.90f);
            boolean needBlockLight = (spectrum.waterMode != 2 && uniforms.manualSpectrum > 0.01f
                && Math.max(Math.max(uniforms.nightFactor, uniforms.twilightDark), uniforms.mcVanillaNight) > 0.01f);
            if (needSurfaceMap) {
                worldSurfaceMap.updateIfNeeded(frameCtx.world, frameCtx.camX, frameCtx.camY, frameCtx.camZ, needBlockLight, spectrum.waterMode != 2);
            }
            if (useSceneDepth) {
                terrainShadowPass.renderOffscreen(frameCtx, uniforms, spectrum, worldSurfaceMap, sceneDepthTex);
            }

            switch (activeLowBind) {
                case 1 -> congestusHero.bindSdf(9);
                case 3 -> stratocumulusHero.bindSdf(9);
                default -> cumulusHero.bindSdf(9);
            }
            cumulonimbusHero.bindSdf(10);

            int writeCloudIdx = cloudPing;
            int readCloudIdx  = 1 - cloudPing;
            boolean reusePausedCloud = useOffscreen && pausedThisFrame && hasPrevCloud
                && lastWrittenCloudTex != 0
                && !Float.isNaN(lastCloudCamX)
                && lastCloudCamX == frameCtx.camX && lastCloudCamY == frameCtx.camY && lastCloudCamZ == frameCtx.camZ
                && prevViewProjNoTrans.equals(frameCtx.viewProjNoTrans);

            if (useOffscreen && !reusePausedCloud) {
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
                shader.setUniformMatrix4f("uInvViewProj", frameCtx.invViewProj);
                shader.setUniformMatrix4f("uInvProj", frameCtx.invProj);
                shader.setUniform1f("uMinCloudY", minCloudY);
                shader.setUniform1f("uTerrainWetness", uniforms.naturalWetness);
                shader.setUniformMatrix4f("uPrevViewProjNoTrans", prevViewProjNoTrans);
                shader.setUniform1i("uHasPrevCloud", hasPrevCloud ? 1 : 0);
                shader.setUniform1i("uCloudFrameIdx", cloudFrameIdx);
                uniforms.upload(shader, frameCtx.camX, frameCtx.camY, frameCtx.camZ);

            int dummy2D = GlUtils.getDummyTex2D();
            GL13.glActiveTexture(GL13.GL_TEXTURE8);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasPrevCloud ? cloudTex[readCloudIdx] : dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, useSceneDepth ? sceneDepthTex : dummy2D);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, cloudFbo[writeCloudIdx]);
            GL11.glViewport(0, 0, cloudW, cloudH);
            RenderSystem.disableDepthTest();
            shader.setUniform1i("uHasSceneDepth", useSceneDepth ? 1 : 0);
            shader.setUniform1i("uRenderPass", 0);
            shader.setUniform3f("uViewportSize", (float) cloudW, (float) cloudH, 0.0f);
            GpuPassProfiler.begin(GpuPassProfiler.Pass.CLOUDS_P0);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GpuPassProfiler.end();
            shader.unbind();
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummy2D);
            }

            frameCtx.restoreFboAndViewport();
            if (useSceneDepth && isSubmerged) {
                terrainShadowPass.compositeOntoTerrain();
            }

            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
            shader.bind();
            if (useOffscreen) {
                shader.setUniform1i("uCloudBuffer2D", 8);
                shader.setUniform1i("uHasPrevCloud", 0);
                shader.setUniform1i("uHasSceneDepth", 0);
                shader.setUniform3f("uViewportSize", (float) frameCtx.viewport[2], (float) frameCtx.viewport[3], 0.0f);
                GL13.glActiveTexture(GL13.GL_TEXTURE8);
                int displayCloudTex = reusePausedCloud ? lastWrittenCloudTex : cloudTex[writeCloudIdx];
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, displayCloudTex);
                shader.setUniform1i("uRenderPass", 1);
                if (!reusePausedCloud) {
                    lastWrittenCloudTex = cloudTex[writeCloudIdx];
                    cloudPing = 1 - cloudPing;
                    if (!pausedThisFrame) cloudFrameIdx++;
                    prevViewProjNoTrans.set(frameCtx.viewProjNoTrans);
                    lastCloudCamX = frameCtx.camX;
                    lastCloudCamY = frameCtx.camY;
                    lastCloudCamZ = frameCtx.camZ;
                    hasPrevCloud = true;
                }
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
                shader.setUniformMatrix4f("uInvViewProj", frameCtx.invViewProj);
                shader.setUniformMatrix4f("uInvProj", frameCtx.invProj);
                shader.setUniform1f("uMinCloudY", minCloudY);
                shader.setUniform1f("uTerrainWetness", uniforms.naturalWetness);
                shader.setUniformMatrix4f("uPrevViewProjNoTrans", prevViewProjNoTrans);
                shader.setUniform1i("uHasPrevCloud", 0);
                shader.setUniform1i("uCloudFrameIdx", cloudFrameIdx);
                uniforms.upload(shader, frameCtx.camX, frameCtx.camY, frameCtx.camZ);
            int dummy2D = GlUtils.getDummyTex2D();
            GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummy2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE8); GL11.glBindTexture(GL11.GL_TEXTURE_2D, dummy2D);
            shader.setUniform1i("uHasSceneDepth", 0);
            shader.setUniform3f("uViewportSize", (float) frameCtx.viewport[2], (float) frameCtx.viewport[3], 0.0f);
            shader.setUniform1i("uRenderPass", 2);
                lastWrittenCloudTex = 0;
                hasPrevCloud = false;
            }
            GpuPassProfiler.begin(GpuPassProfiler.Pass.SKY_P1);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            GpuPassProfiler.end();
            shader.unbind();

            GL13.glActiveTexture(GL13.GL_TEXTURE10); GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);  GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0); GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE8);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE7);  GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE6);  GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE5);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE4);  GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE3);  GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);  GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        } finally {
            frameCtx.end();
        }
    }

    public void onAfterEntities(WorldRenderContext ctx) {
        if (!commonInitialized) return;
        frameCtx.begin(ctx, (float) simTimeSec, false, false);
        try {
            collectFrameEntities(frameCtx.world);
            optimPostPass.updateLights(frameCtx.world, frameCtx.camera, frameLightning, frameEndCrystals);
            boolean needCloudFg = (frameCtx.isOverworld && lastWrittenCloudTex > 0 && lastMinCloudY < 500.0f)
                && (!worldSurfaceMap.coversWorld(frameCtx.world, frameCtx.camX, frameCtx.camZ)
                    || frameCtx.camY >= lastMinCloudY - 14.0f
                    || worldSurfaceMap.getMaxMbY() >= lastMinCloudY - 14.0f);
            boolean needRadianceSnap = frameCtx.isNether || frameCtx.isEnd
                || terrainShadowPass.isReadyThisFrame()
                || (OptimPostPass.activePointLightCount > 0)
                || (frameCtx.isOverworld && Math.max(uniforms.sunsetFactor, uniforms.duskFactor) > 0.02f && uniforms.nightFactor < 0.90f)
                || (frameCtx.isOverworld && uniforms.lightningFlash > 0.005f)
                || needCloudFg;
            optimWaterPass.captureOpaqueSnapshot(frameCtx, spectrum, uniforms.terrainWetness, needRadianceSnap);
            radianceWetPass.renderAfterEntities(
                frameCtx,
                uniforms,
                spectrum,
                worldSurfaceMap,
                terrainShadowPass,
                optimWaterPass,
                cloudTextures,
                midCloudsMap,
                highCloudsMap,
                needCloudFg ? lastWrittenCloudTex : 0,
                needCloudFg ? lastMinCloudY : 9999.0f
            );
            if (frameCtx.isOverworld && radianceWetPass.didCompositeLastFrame() && optimWaterPass.isReadyToRender(spectrum, frameCtx.camera)) {
                optimWaterPass.captureLitOpaqueColor(frameCtx);
            }
        } finally {
            frameCtx.end();
        }
    }

    public void onAfterTranslucent(WorldRenderContext ctx) {
        if (!commonInitialized) return;
        frameCtx.begin(ctx, (float) simTimeSec, true, false);
        try {
            boolean renderedWater = false;
            if (frameCtx.isOverworld && optimWaterPass.isReadyToRender(spectrum, frameCtx.camera)) {
                optimWaterPass.renderWaterPass(
                    frameCtx,
                    uniforms,
                    spectrum,
                    worldSurfaceMap,
                    terrainShadowPass,
                    cloudTextures,
                    midCloudsMap,
                    highCloudsMap,
                    frameWakeEntities
                );
                renderedWater = true;
            }
            int postDepthTex = renderedWater
                ? optimWaterPass.getTransDepthTex()
                : optimWaterPass.capturePostTranslucentDepth(frameCtx);
            optimPostPass.renderPostPass(frameCtx, uniforms, postDepthTex);
        } finally {
            clearFrameEntities();
            frameCtx.end();
        }
    }

    public void destroy() {
        if (cloudTexPreloadFuture != null) {
            try { cloudTexPreloadFuture.join(); } catch (Exception ignored) {}
            cloudTexPreloadFuture = null;
        }
        if (overworldPreloadFuture != null) {
            try { overworldPreloadFuture.join(); } catch (Exception ignored) {}
            overworldPreloadFuture = null;
        }
        if (shader != null) { shader.destroy(); shader = null; }
        for (int i = 0; i < 2; i++) {
            if (cloudTex[i] != 0) { GL11.glDeleteTextures(cloudTex[i]); cloudTex[i] = 0; }
            if (cloudFbo[i] != 0) { GL30.glDeleteFramebuffers(cloudFbo[i]); cloudFbo[i] = 0; }
        }
        cloudTextures.destroy();
        cumulusHero.destroy();
        congestusHero.destroy();
        cumulonimbusHero.destroy();
        stratocumulusHero.destroy();
        overcastHero.destroy();
        midCloudsMap.destroy();
        highCloudsMap.destroy();
        worldSurfaceMap.destroy();
        terrainShadowPass.destroy();
        optimWaterPass.destroy();
        radianceWetPass.destroy();
        optimPostPass.destroy();
        clearFrameEntities();
        endSkyPass.destroy();
        GlUtils.destroyShared();
    }
}