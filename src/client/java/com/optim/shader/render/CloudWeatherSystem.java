package com.optim.shader.render;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;

import net.minecraft.entity.LightningEntity;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.math.Vec3d;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.text.Text;
import net.minecraft.world.level.ServerWorldProperties;

/**
 * Meteorological multi-layer cloud controller with:
 * - Clean 0..11 genus mapping (no dead Lenticular slot)
 * - World-change state reset & accurate singleplayer 4-minute rain countdown
 * - Option A monumental solitary supercell placement (~2.6 km ahead, 34 deg tall)
 */
public class CloudWeatherSystem {

    public static final class Regime {
        public final String name;
        public final float weight;
        public final int lowGenus;      // -1 none, 0 Cu, 1 Congestus, 3 Sc, 4 St
        public final float lowAlt;
        public final float lowCov;
        public final int midGenus;      // -1 none, 6 Ac, 7 As
        public final float midAlt;
        public final float midOp;
        public final int highGenus;     // -1 none, 8 Cc, 9 Cs (22 halo), 10 Ci
        public final float highAlt;
        public final float highOp;
        public final float stormDarken;
        public final boolean solitarySupercell;

        public Regime(String name, float weight,
                      int lowGenus, float lowAlt, float lowCov,
                      int midGenus, float midAlt, float midOp,
                      int highGenus, float highAlt, float highOp,
                      float stormDarken, boolean solitarySupercell) {
            this.name = name;
            this.weight = weight;
            this.lowGenus = lowGenus;
            this.lowAlt = lowAlt;
            this.lowCov = lowCov;
            this.midGenus = midGenus;
            this.midAlt = midAlt;
            this.midOp = midOp;
            this.highGenus = highGenus;
            this.highAlt = highAlt;
            this.highOp = highOp;
            this.stormDarken = stormDarken;
            this.solitarySupercell = solitarySupercell;
        }
    }

    private static final Regime[] CLEAR_REGIMES = new Regime[] {
        new Regime("Fair Cumulus + Cirrus",       0.25f,  0, 210f, 0.44f,  6, 720f, 0.18f, 10, 1450f, 0.36f, 0.00f, false),
        new Regime("Solitary Supercell Anvil",    0.09f,  0, 205f, 0.24f,  6, 760f, 0.24f, 10, 1480f, 0.45f, 0.14f, true),
        new Regime("Broken Stratocumulus",        0.21f,  3, 185f, 0.64f,  6, 680f, 0.38f, 10, 1420f, 0.22f, 0.08f, false),
        new Regime("Convective Congestus Towers", 0.11f,  1, 205f, 0.44f,  6, 740f, 0.32f, 10, 1450f, 0.40f, 0.08f, false),
        new Regime("Mackerel & Altocumulus",      0.10f,  0, 225f, 0.22f,  6, 700f, 0.56f,  8, 1320f, 0.68f, 0.02f, false),
        new Regime("Warm Front (22 Halo)",        0.10f, -1, 195f, 0.00f,  7, 640f, 0.48f,  9, 1220f, 0.72f, 0.12f, false),
        new Regime("Misty Stratus Overcast",      0.07f,  4, 170f, 0.88f,  7, 620f, 0.38f, -1, 1260f, 0.00f, 0.20f, false),
        new Regime("Clear / High Cirrus",         0.07f, -1, 210f, 0.00f, -1, 720f, 0.00f, 10, 1450f, 0.32f, 0.00f, false)
    };

    private static final float LOOKAHEAD_TICKS = 4800.0f; // 4 minutes before rain
    private static final float FRONT_START_M   = -9800.0f;
    private static final float FRONT_OVERHEAD  =   800.0f;
    private static final float FRONT_FULL_M    =  8800.0f;
    private float windDirX = 0.93473f;
    private float windDirZ = 0.35536f;

    public String activeRegimeName = CLEAR_REGIMES[0].name;
    public int lowGenus = 0;
    public float lowAlt = 210f;
    public float lowCov = 0.44f;
    public int midGenus = 6;
    public float midAlt = 720f;
    public float midOp = 0.18f;
    public int highGenus = 10;
    public float highAlt = 1450f;
    public float highOp = 0.36f;
    public float stormDarken = 0.0f;

    public float frontLead = -14000.0f;
    public float frontStrength = 0.0f;
    public float frontThunder = 0.0f;
    public float rainMorph = 0.0f;
    public float terrainWetness = 0.0f;
    public float naturalWetness = 0.0f;
    public float lightningFlash = 0.0f;
    public float lightningBoltVis = 0.0f;
    public float lightningSeed = 0.0f;
    public float lightningDirX = 0.0f;
    public float lightningDirY = 0.34f;
    public float lightningDirZ = -0.94f;
    private float lightningTimer = 1.8f;
    private float lightningAge = 99.0f;
    private float lightningPeak = 0.85f;
    private boolean lightningShowProceduralBolt = false;
    private int lastMcLightningTicks = 0;
    private int lastLightningEntityId = Integer.MIN_VALUE;
    public float supercellActive = 0.0f;
    public float supercellX = 0.0f;
    public float supercellY = 175.0f;
    public float supercellZ = 0.0f;
    public int supercellVariant = 0;

    private Object lastSessionToken = null;
    private long lastNanos = 0L;
    private int lastRerollCount = 0;
    private int currentRegimeIdx = 0;
    private boolean initializedRegime = false;
    private long lastRegimeSlot = Long.MIN_VALUE;
    private boolean prevTestFront = false;
    private float testFrontElapsed = 0.0f;
    private boolean supercellPlaced = false;
    private int lastManualGenus = SkySpectrumController.GENUS_AUTO;
    private float lastCloudCoverage = Float.NaN;
    private final int[] spCountdownBuf = new int[2];

    private void resetForNewWorld() {
        initializedRegime = false;
        lastRegimeSlot = Long.MIN_VALUE;
        supercellPlaced = false;
        supercellActive = 0.0f;
        frontLead = -14000.0f;
        frontStrength = 0.0f;
        frontThunder = 0.0f;
        rainMorph = 0.0f;
        stormDarken = 0.0f;
        terrainWetness = 0.0f;
        naturalWetness = 0.0f;
        lightningFlash = 0.0f;
        lightningBoltVis = 0.0f;
        lightningAge = 99.0f;
        lightningTimer = 1.8f;
        lastMcLightningTicks = 0;
        lastLightningEntityId = Integer.MIN_VALUE;
        prevTestFront = false;
        testFrontElapsed = 0.0f;
        lastCloudCoverage = Float.NaN;
    }

    public void update(ClientWorld world, float tickDelta, SkySpectrumController spectrum, float camX, float camY, float camZ, float camYaw, java.util.List<LightningEntity> lightningEntities) {
        MinecraftClient mcSess = MinecraftClient.getInstance();
        Object session = (mcSess != null) ? mcSess.getNetworkHandler() : null;
        if (session != lastSessionToken) {
            lastSessionToken = session;
            resetForNewWorld();
            spectrum.testStormFront = false;
        }

        long now = System.nanoTime();
        boolean paused = (MinecraftClient.getInstance() != null && MinecraftClient.getInstance().isPaused());
        float dt = (paused || lastNanos == 0L) ? (paused ? 0.0f : 0.016f) : Math.min((now - lastNanos) * 1e-9f, 0.25f);
        lastNanos = now;
        double wRad = Math.toRadians(spectrum.windAngleDeg);
        windDirX = (float) Math.cos(wRad);
        windDirZ = (float) Math.sin(wRad);

        // Manual single-genus inspection mode (0..10)
        if (spectrum.cloudGenus != SkySpectrumController.GENUS_AUTO) {
            int g = spectrum.cloudGenus;
            spectrum.testStormFront = false;
            prevTestFront = false;
            activeRegimeName = SkySpectrumController.GENUS_NAMES[Math.max(0, Math.min(g, SkySpectrumController.GENUS_NAMES.length - 1))];
            spectrum.activeRegimeName = activeRegimeName;
            frontLead = -14000.0f;
            frontStrength = 0.0f;
            float manualThunder = (world != null) ? world.getThunderGradient(tickDelta) : 0.0f;
            frontThunder = (manualThunder > 0.15f) ? smoothstep(0.15f, 0.85f, manualThunder) : 0.0f;
            float manualRain = (world != null) ? Math.max(world.getRainGradient(tickDelta), manualThunder) : 0.0f;
            rainMorph = manualRain;

            if (g == 2) {
                if (lastManualGenus != 2 || !supercellPlaced) {
                    placeSupercellAhead(camX, camZ, camYaw, 2600.0f);
                }
                driftSupercell(dt, spectrum.cloudWindSpeed, camX, camZ, camYaw);
                supercellActive = 1.0f;
                lowGenus = 0;
                lowAlt = 200f;
                lowCov = Math.min(0.24f, spectrum.cloudCoverage * 0.42f);
                midGenus = -1;
                midOp = 0.0f;
                highGenus = 10;
                highAlt = 1480f;
                highOp = 0.32f;
                stormDarken = Math.max(0.16f, manualRain * 0.85f);
            } else {
                supercellActive = 0.0f;
                supercellPlaced = false;
                lowGenus = (g <= 5) ? g : -1;
                lowAlt = spectrum.cloudAltLow;
                lowCov = spectrum.cloudCoverage;
                midGenus = (g == 6 || g == 7) ? g : -1;
                midAlt = (g == 6) ? 700f : 640f;
                midOp = (midGenus >= 0) ? 1.0f : 0.0f;
                highGenus = (g >= 8 && g <= 10) ? g : -1;
                highAlt = (g == 8) ? 1320f : (g == 9 ? 1220f : 1450f);
                highOp = (highGenus >= 0) ? 1.0f : 0.0f;
                stormDarken = Math.max((g == 5) ? 0.76f : 0.0f, manualRain * 0.85f);
            }
                    // Smooth physical ground wetness (wets over ~22s in rain, dries slowly over ~55s after storm)
            updateTerrainWetness(world, tickDelta, spectrum, dt);
            updateLightning(world, tickDelta, spectrum, camX, camY, camZ, camYaw, dt, lightningEntities);
            lastManualGenus = g;
            return;
        }
        lastManualGenus = SkySpectrumController.GENUS_AUTO;

        long slot = (world != null) ? Math.floorDiv(world.getTime(), 12000L) : 0L;
        boolean rerolled = (spectrum.autoRerollCount != lastRerollCount);
        if (rerolled) {
            lastRerollCount = spectrum.autoRerollCount;
            lastRegimeSlot = slot;
            if (CLEAR_REGIMES.length > 1) {
                int nextIdx = ThreadLocalRandom.current().nextInt(CLEAR_REGIMES.length - 1);
                currentRegimeIdx = (nextIdx >= currentRegimeIdx) ? (nextIdx + 1) : nextIdx;
            }
            initializedRegime = true;
            supercellPlaced = false;
        } else if (!initializedRegime || slot != lastRegimeSlot) {
            lastRegimeSlot = slot;
            currentRegimeIdx = pickWeightedIndex(slot, spectrum.cloudSeedHash);
            initializedRegime = true;
            supercellPlaced = false;
        }

        Regime base = CLEAR_REGIMES[currentRegimeIdx];

        float rain = (world != null) ? world.getRainGradient(tickDelta) : 0.0f;
        float thunder = (world != null) ? world.getThunderGradient(tickDelta) : 0.0f;
        int[] spCountdown = getSingleplayerWeatherCountdown();
        int ticksUntilRain = spCountdown[0];
        boolean willThunder = (spCountdown[1] == 1);

        if (spectrum.testStormFront && !prevTestFront) {
            testFrontElapsed = 0.0f;
            frontLead = FRONT_START_M;
            frontStrength = 1.0f;
            rainMorph = 0.0f;
            placeSupercellUpwind(camX, camZ, 3400.0f);
            sendActionBar("Approaching Storm Front (45s preview)");
        }
        prevTestFront = spectrum.testStormFront;

        String displayStatus = base.name;
        float targetDarken = base.stormDarken;
        float targetSupercell = base.solitarySupercell ? 1.0f : 0.0f;

        if (spectrum.testStormFront) {
            testFrontElapsed += dt;
            float frac = Math.min(testFrontElapsed / 45.0f, 1.0f);
            frontLead = FRONT_START_M + (FRONT_FULL_M - FRONT_START_M) * frac;
            frontStrength = smoothstep(0.0f, 0.08f, frac);
            rainMorph = smoothstep(0.50f, 0.90f, frac) * 0.85f;
            frontThunder = 0.35f;
            targetSupercell = 1.0f;
            displayStatus = (frontLead < 0.0f)
                ? String.format("Storm Front Approaching (%.1f km)", Math.abs(frontLead) / 1000.0f)
                : "Rain Deck Overhead (Preview)";
            if (testFrontElapsed >= 50.0f) {
                spectrum.testStormFront = false;
                prevTestFront = false;
            }
        } else if (rain > 0.02f || thunder > 0.02f) {
            if (frontStrength < 0.05f && frontLead < FRONT_START_M) {
                frontLead = -2600.0f;
            }
            frontStrength = Math.min(1.0f, frontStrength + dt * 0.14f);
            float targetLead = FRONT_OVERHEAD + (FRONT_FULL_M - FRONT_OVERHEAD) * smoothstep(0.0f, 1.0f, Math.max(rain, thunder));
            if (frontLead < targetLead) {
                frontLead = Math.min(targetLead, frontLead + dt * 260.0f);
            }
            float targetMorph = smoothstep(0.02f, 0.95f, Math.max(rain, thunder));
            rainMorph += (targetMorph - rainMorph) * (1.0f - (float) Math.exp(-dt * 0.16));

            float targetTh = (thunder > 0.15f) ? smoothstep(0.15f, 0.85f, thunder) : 0.0f;
            frontThunder += (targetTh - frontThunder) * (1.0f - (float) Math.exp(-dt * 1.4));
            if (thunder > 0.20f) {
                targetSupercell = 1.0f;
                if (!supercellPlaced) placeSupercellAhead(camX, camZ, camYaw, 2400.0f);
            }
            displayStatus = (thunder > 0.25f) ? "Supercell Thunderstorm" : "Nimbostratus Rain Deck";
        } else if (ticksUntilRain > 0 && ticksUntilRain <= (int) LOOKAHEAD_TICKS) {
            float preFrac = 1.0f - (ticksUntilRain / LOOKAHEAD_TICKS);
            float targetLead = FRONT_START_M + (FRONT_OVERHEAD - FRONT_START_M) * preFrac;
            if (frontStrength < 0.02f) {
                frontLead = targetLead;
            } else {
                frontLead += (targetLead - frontLead) * (1.0f - (float) Math.exp(-dt * 0.4));
            }
            frontStrength = smoothstep(0.0f, 0.10f, preFrac);
            rainMorph = Math.max(0.0f, rainMorph - dt * 0.12f);
            float targetTh = willThunder ? 0.85f : 0.0f;
            frontThunder += (targetTh - frontThunder) * (1.0f - (float) Math.exp(-dt * 0.20));
            if (willThunder) {
                targetSupercell = smoothstep(0.05f, 0.35f, preFrac);
                if (!supercellPlaced) placeSupercellUpwind(camX, camZ, 3600.0f);
            }
            displayStatus = String.format("Rain Front %.1f km Away (%ds)", Math.max(0.0f, -frontLead / 1000.0f), ticksUntilRain / 20);
        } else {
            frontThunder = 0.0f;
            if (frontStrength > 0.001f || rainMorph > 0.001f) {
                frontStrength = Math.max(0.0f, frontStrength - dt * 0.34f);
                rainMorph = Math.max(0.0f, rainMorph - dt * 0.42f);
                frontLead += dt * 360.0f;
                if (frontStrength <= 0.001f && rainMorph <= 0.001f) {
                    frontLead = -14000.0f;
                }
            }
        }

        if (targetSupercell > 0.05f) {
            if (!supercellPlaced) {
                placeSupercellAhead(camX, camZ, camYaw, 2600.0f);
            }
            driftSupercell(dt, spectrum.cloudWindSpeed, camX, camZ, camYaw);
        } else if (supercellActive < 0.01f) {
            supercellPlaced = false;
        }
        supercellActive += (targetSupercell - supercellActive) * (rerolled ? 1.0f : (1.0f - (float) Math.exp(-dt * 0.45)));

        if (rerolled) {
            sendActionBar("Auto Sky: " + base.name);
        }
        activeRegimeName = displayStatus;
        spectrum.activeRegimeName = displayStatus;

        float k = rerolled ? 1.0f : (1.0f - (float) Math.exp(-dt * 0.22));
        lowGenus = base.lowGenus;
        midGenus = base.midGenus;
        highGenus = base.highGenus;

        float covBias = (spectrum.cloudCoverage - 0.55f) * 0.45f;
        float targetCov = Math.max(0.0f, Math.min(0.96f, base.lowCov + covBias));
        boolean covChanged = !Float.isNaN(lastCloudCoverage) && Math.abs(spectrum.cloudCoverage - lastCloudCoverage) > 1e-4f;
        lastCloudCoverage = spectrum.cloudCoverage;

        float frontOverheadDark = Math.max(
            smoothstep(-3200.0f, 3200.0f, frontLead) * frontStrength,
            rainMorph
        ) * (0.90f - frontThunder * 0.04f);
        targetDarken = Math.max(targetDarken, frontOverheadDark);

        lowAlt      += (base.lowAlt   - lowAlt)      * k;
        lowCov      += (targetCov     - lowCov)      * ((rerolled || covChanged) ? 1.0f : k);
        midAlt      += (base.midAlt   - midAlt)      * k;
        midOp       += (base.midOp    - midOp)       * k;
        highAlt     += (base.highAlt  - highAlt)     * k;
        highOp      += (base.highOp   - highOp)      * k;
        float darkRate = (targetDarken < stormDarken) ? 0.95f : 0.35f;
        stormDarken += (targetDarken - stormDarken) * (1.0f - (float) Math.exp(-dt * darkRate));
        // Smooth physical ground wetness (wets over ~22s in rain, dries slowly over ~55s after storm)
        updateTerrainWetness(world, tickDelta, spectrum, dt);
        updateLightning(world, tickDelta, spectrum, camX, camY, camZ, camYaw, dt, lightningEntities);
    }
    private void updateLightning(ClientWorld world, float tickDelta, SkySpectrumController spectrum,
                                 float camX, float camY, float camZ, float camYaw, float dt,
                                 java.util.List<LightningEntity> lightningEntities) {
        int mcTicks = (world != null) ? world.getLightningTicksLeft() : 0;
        LightningEntity nearestBolt = null;
        double bestBoltD2 = Double.MAX_VALUE;
        if (lightningEntities != null) {
            for (int i = 0; i < lightningEntities.size(); i++) {
                LightningEntity le = lightningEntities.get(i);
                Vec3d p = le.getPos();
                double d2 = (p.x - camX) * (p.x - camX) + (p.z - camZ) * (p.z - camZ);
                if (d2 < bestBoltD2) { bestBoltD2 = d2; nearestBolt = le; }
            }
        }
        int boltId = (nearestBolt != null) ? nearestBolt.getId() : Integer.MIN_VALUE;
        boolean newRealStrike = (mcTicks > lastMcLightningTicks) || (nearestBolt != null && boltId != lastLightningEntityId);
        lastMcLightningTicks = mcTicks;
        if (nearestBolt != null) lastLightningEntityId = boltId;

        if (newRealStrike) {
            lightningAge = 0.0f;
            lightningPeak = 1.0f;
            lightningShowProceduralBolt = false;
            lightningSeed = ThreadLocalRandom.current().nextFloat() * 100.0f;
            if (nearestBolt != null) {
                Vec3d p = nearestBolt.getPos();
                float dx = (float) (p.x - camX);
                float dy = (float) (p.y + 18.0 - camY);
                float dz = (float) (p.z - camZ);
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len > 1e-3f) { lightningDirX = dx / len; lightningDirY = dy / len; lightningDirZ = dz / len; }
            } else {
                double rad = Math.toRadians(camYaw);
                lightningDirX = (float) (-Math.sin(rad) * 0.90);
                lightningDirY = 0.43f;
                lightningDirZ = (float) (Math.cos(rad) * 0.90);
            }
            lightningTimer = 2.6f + ThreadLocalRandom.current().nextFloat() * 3.5f;
        } else {
            float liveThunder = (world != null) ? world.getThunderGradient(tickDelta) : 0.0f;
            float thStrength = Math.max(frontThunder, liveThunder);
            if (thStrength > 0.22f) {
                lightningTimer -= dt * (0.75f + 0.85f * thStrength);
                if (lightningTimer <= 0.0f) {
                    var rng = ThreadLocalRandom.current();
                    lightningAge = 0.0f;
                    lightningPeak = 0.68f + rng.nextFloat() * 0.30f;
                    lightningSeed = rng.nextFloat() * 100.0f;
                    lightningShowProceduralBolt = (rng.nextFloat() < 0.74f);
                    double azDeg = camYaw + (rng.nextDouble() - 0.5) * 115.0;
                    double elevDeg = 13.0 + rng.nextDouble() * 20.0;
                    double az = Math.toRadians(azDeg);
                    double el = Math.toRadians(elevDeg);
                    float cEl = (float) Math.cos(el);
                    lightningDirX = (float) (-Math.sin(az) * cEl);
                    lightningDirY = (float) Math.sin(el);
                    lightningDirZ = (float) (Math.cos(az) * cEl);
                    lightningTimer = 2.4f + rng.nextFloat() * 4.4f;
                }
            } else {
                lightningTimer = Math.min(lightningTimer, 1.6f);
            }
        }

        lightningAge += dt;
        float env = 0.0f;
        if (lightningAge < 0.36f) {
            float p1 = (float) Math.exp(-Math.pow((lightningAge - 0.025f) / 0.036f, 2.0));
            float p2 = 0.86f * (float) Math.exp(-Math.pow((lightningAge - 0.145f) / 0.048f, 2.0));
            float tail = 0.34f * (float) Math.exp(-lightningAge * 9.5f);
            env = Math.min(1.0f, Math.max(Math.max(p1, p2), tail));
        }
        if (mcTicks > 0) env = Math.max(env, 0.85f);
        lightningFlash = env * lightningPeak;
        lightningBoltVis = (lightningShowProceduralBolt && lightningAge < 0.28f)
            ? (float) Math.min(1.0, Math.pow(env, 0.65) * 1.15)
            : 0.0f;
    }
    private void updateTerrainWetness(ClientWorld world, float tickDelta, SkySpectrumController spectrum, float dt) {
        float liveRain = (world != null) ? world.getRainGradient(tickDelta) : 0.0f;
        float natTarget = Math.max(liveRain, rainMorph);
        float natRate = (natTarget > naturalWetness) ? 0.140f : 0.045f;
        naturalWetness += (natTarget - naturalWetness) * (1.0f - (float) Math.exp(-dt * natRate));

        float targetWet;
        if (spectrum.wetMode == 1) {
            targetWet = 1.0f;
        } else if (spectrum.wetMode == 2) {
            targetWet = 0.0f;
        } else {
            targetWet = natTarget;
        }
        float wetRate = (targetWet > terrainWetness) ? 0.140f : 0.045f;
        if (spectrum.wetMode != 0) wetRate = 1.2f;
        terrainWetness += (targetWet - terrainWetness) * (1.0f - (float) Math.exp(-dt * wetRate));
    }

    private void placeSupercellAhead(float camX, float camZ, float camYaw, float dist) {
        double rad = Math.toRadians(camYaw + 8.0);
        float fx = (float) -Math.sin(rad);
        float fz = (float) Math.cos(rad);
        supercellX = camX + fx * dist;
        supercellY = 175.0f;
        supercellZ = camZ + fz * dist;
        supercellVariant = ThreadLocalRandom.current().nextInt(4);
        supercellPlaced = true;
    }

    private void placeSupercellUpwind(float camX, float camZ, float dist) {
        supercellX = camX - windDirX * dist;
        supercellY = 175.0f;
        supercellZ = camZ - windDirZ * dist;
        supercellVariant = ThreadLocalRandom.current().nextInt(4);
        supercellPlaced = true;
    }

    private void driftSupercell(float dt, float windSpeed, float camX, float camZ, float camYaw) {
        supercellX += windDirX * windSpeed * dt * 0.75f;
        supercellZ += windDirZ * windSpeed * dt * 0.75f;
        float dx = supercellX - camX;
        float dz = supercellZ - camZ;
        if (dx * dx + dz * dz > 12000.0f * 12000.0f) {
            placeSupercellAhead(camX, camZ, camYaw, 3200.0f);
        }
    }

    private int pickWeightedIndex(long slot, float seedHash) {
        long seedBits = Float.floatToRawIntBits(seedHash) * 0x9E3779B97F4A7C15L;
        float roll = hash01(((slot + 37L) * 1664525L + 1013904223L) ^ seedBits);
        float acc = 0.0f;
        for (int i = 0; i < CLEAR_REGIMES.length; i++) {
            acc += CLEAR_REGIMES[i].weight;
            if (roll <= acc) return i;
        }
        return 0;
    }

    private int[] getSingleplayerWeatherCountdown() {
        IntegratedServer server = MinecraftClient.getInstance().getServer();
        if (server == null || server.isStopped()) {
            spCountdownBuf[0] = -1;
            spCountdownBuf[1] = 0;
            return spCountdownBuf;
        }
        ServerWorldProperties props = server.getSaveProperties().getMainWorldProperties();
        if (props.isRaining()) {
            spCountdownBuf[0] = 0;
            spCountdownBuf[1] = props.isThundering() ? 1 : 0;
            return spCountdownBuf;
        }
        int clearT = props.getClearWeatherTime();
        int rainT = props.getRainTime();
        int thunderT = props.getThunderTime();
        int ticksUntilRain = (clearT > 0) ? clearT : rainT;
        int willThunder = (thunderT > 0 && thunderT <= ticksUntilRain + 600) ? 1 : 0;
        spCountdownBuf[0] = ticksUntilRain;
        spCountdownBuf[1] = willThunder;
        return spCountdownBuf;
    }

    private static void sendActionBar(String msg) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal(msg), true);
        }
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - e0) / Math.max(e1 - e0, 1e-5f)));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float hash01(long x) {
        x ^= (x >>> 33);
        x *= 0xff51afd7ed558ccdL;
        x ^= (x >>> 33);
        return ((x >>> 40) & 0xFFFFFFL) / 16777216.0f;
    }
}
