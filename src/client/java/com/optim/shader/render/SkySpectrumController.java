package com.optim.shader.render;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.network.packet.s2c.play.WorldTimeUpdateS2CPacket;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.GameRules;
import org.joml.Vector3f;

/**
 * Optim Real-Time 2D Funnel Sky Spectrum Controller:
 * X = timeNorm (0.00 Midday -> 0.42 Golden -> 0.58 Sunset -> 0.72 Dusk Break -> 0.86 Blue Hour -> 1.00 Night)
 * Y = spectrumMood (0.00 Cool/Golden Breadth -> 1.00 Deep Coral/Pink/Magenta Breadth)
 */
public class SkySpectrumController {
    public static final int GENUS_AUTO = 11;

    public static final String[] GENUS_NAMES = {
        "Cumulus",                  // 0
        "Cumulus Congestus",        // 1
        "Cumulonimbus (Supercell)", // 2
        "Stratocumulus",            // 3
        "Stratus",                  // 4
        "Nimbostratus",             // 5
        "Altocumulus",              // 6
        "Altostratus",              // 7
        "Cirrocumulus",             // 8
        "Cirrostratus (22 Halo)",   // 9
        "Cirrus",                   // 10
        "Realistic Weather (Auto)"  // 11
    };

    public boolean syncWorldTime = true;
    public boolean playCycle = false;
    public float timeNorm = 0.05f;        // 0.00 (Midday) .. 1.00 (Night)
    public float spectrumMood = 0.54f;    // 0.00 (Soft/Golden) .. 1.00 (Rich Pink/Magenta Breadth)
    public float cloudCoverage = 0.58f;   // 0..1
    public float cloudSize = 1.10f;       // 0.60..1.80x
    public float crepuscularRays = 0.72f;      // 0..1 (live sky-only cloud-gap sunbeams)
    public float savedCrepuscularRays = 0.72f; // 0..1 (persistent user preference)
    public float cloudDensity = 0.055f;   // 0.01..0.12
    public float hazeDensity = 0.52f;     // 0..1
    public float cloudAltLow = 192.0f;    // 128..420
    public float cloudWindSpeed = 6.5f;   // 0..25
    public int cloudGenus = GENUS_AUTO;
    public int autoRerollCount = 0;
    public String activeRegimeName = "Fair Cumulus + Cirrus";
    public boolean testStormFront = false;
    public int cloudResPreset = 0;        // 0 = 50%, 1 = 75%, 2 = 100%
    public int terrainFxMode = 0;         // 0 = Cloud+AO+RT, 1 = Cloud Only, 2 = OFF
    public int waterMode = 0;             // 0 = Optim+SSR, 1 = Fast, 2 = Vanilla
    public int giMode = 1;                // 0 = OFF, 1 = SSGI ON
    public int wetMode = 0;               // 0 = Auto, 1 = Force Wet, 2 = Dry

    public int spectrumRevision = 0;      // Bumps on UI drag/preset so cloud TAA responds immediately
    public float cloudSeedX = 0.0f;
    public float cloudSeedZ = 0.0f;
    public float cloudSeedHash = 0.0f;
    public float windAngleDeg = 112.0f;
    private long spectrumPathSeed = 0L;
    private long activePathHalfDay = 0L;
    public boolean customMood = false;
    private float playTimeNorm = 0.0f;
    private float manualSunX = 0.0f;
    private float manualSunY = 0.927f;
    private boolean hasManualSunAnchor = false;
    private long lastRemoteCmdNanos = 0L;
    private long pendingRemoteTick = Long.MIN_VALUE;
    private int playGeneration = 0;
    private volatile int cancelledPlayGen = -1;
    private int serverPlayGen = -1;
    private long lastPushedServerTod = Long.MIN_VALUE;
    private long lastSentPlayTick = Long.MIN_VALUE;
    private long lastObservedMcTime = Long.MIN_VALUE;
    private ClientWorld lastTimeWorld = null;

    private static double vanillaSkyAngle(double tick) {
        double d = (tick / 24000.0 - 0.25) % 1.0;
        if (d < 0.0) d += 1.0;
        double e = 0.5 - Math.cos(d * Math.PI) * 0.5;
        return (d * 2.0 + e) / 3.0;
    }

    private static float vanillaSunY(double tick) {
        return (float) Math.cos(vanillaSkyAngle(tick) * Math.PI * 2.0);
    }

    public static double timeNormToMcTickExact(float tNorm) {
        return timeNormToMcTickExact(tNorm, true);
    }

    public static double timeNormToMcTickExact(float tNorm, boolean snapDayNight) {
        float t = clamp01(tNorm);
        if (snapDayNight) {
            if (t <= 0.002f) return 6000.0;
            if (t >= 0.995f) return 18000.0;
        }
        float targetSunY;
        if (t <= 0.30f) {
            targetSunY = 0.22f - (t / 0.30f) * 0.11f;
        } else if (t <= 0.49f) {
            targetSunY = 0.11f - ((t - 0.30f) / 0.19f) * 0.11f;
        } else if (t <= 0.53f) {
            targetSunY = -((t - 0.49f) / 0.04f) * 0.035f;
        } else if (t <= 0.76f) {
            targetSunY = -0.035f - ((t - 0.53f) / 0.23f) * 0.115f;
        } else if (t <= 0.88f) {
            targetSunY = -0.15f - ((t - 0.76f) / 0.12f) * 0.065f;
        } else {
            targetSunY = -0.215f - ((t - 0.88f) / 0.12f) * 0.055f;
        }
        double lo = 11900.0, hi = 14000.0;
        for (int i = 0; i < 16; i++) {
            double mid = 0.5 * (lo + hi);
            if (vanillaSunY(mid) > targetSunY) lo = mid; else hi = mid;
        }
        return 0.5 * (lo + hi);
    }

    public static long timeNormToMcTick(float tNorm) {
        return Math.round(timeNormToMcTickExact(tNorm));
    }

    public boolean setRealWorldTime(long targetTick, boolean allowRemoteCmd) {
        return setRealWorldTime(targetTick, allowRemoteCmd, false);
    }

    public boolean setRealWorldTime(long targetTick, boolean allowRemoteCmd, boolean fromPlayCycle) {
        if (!isCreativePlayer()) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null) return false;
        final int gen = playGeneration;
        if (fromPlayCycle && gen == cancelledPlayGen) return true;
        long normTick = Math.floorMod(targetTick, 24000L);
        IntegratedServer server = mc.getServer();
        if (server != null && !server.isStopped()) {
            long curTod = Math.max(mc.world.getTimeOfDay(), 0L);
            long dayBase = Math.floorDiv(curTod, 24000L) * 24000L;
            long newTod = dayBase + normTick;
            syncWorldTime = true;
            if (fromPlayCycle) {
                if (newTod == lastSentPlayTick) return true;
                lastSentPlayTick = newTod;
            } else {
                lastSentPlayTick = Long.MIN_VALUE;
                if (newTod == lastObservedMcTime) return true;
                lastObservedMcTime = newTod;
                mc.world.setTimeOfDay(newTod);
            }
            server.execute(() -> {
                if (server.isStopped()) return;
                if (fromPlayCycle) {
                    if (gen == cancelledPlayGen) return;
                    if (gen != serverPlayGen) {
                        serverPlayGen = gen;
                        lastPushedServerTod = Long.MIN_VALUE;
                    }
                    ServerWorld owCheck = server.getOverworld();
                    if (owCheck != null && lastPushedServerTod != Long.MIN_VALUE
                            && Math.abs(owCheck.getTimeOfDay() - lastPushedServerTod) > 100L) {
                        cancelledPlayGen = gen;
                        server.getPlayerManager().sendToAll(new WorldTimeUpdateS2CPacket(
                            owCheck.getTime(), owCheck.getTimeOfDay(), owCheck.getGameRules().getBoolean(GameRules.DO_DAYLIGHT_CYCLE)
                        ));
                        mc.execute(() -> {
                            if (playGeneration == gen) {
                                playCycle = false;
                                syncWorldTime = true;
                                customMood = false;
                                lastSentPlayTick = Long.MIN_VALUE;
                                spectrumRevision++;
                            }
                        });
                        return;
                    }
                }
                for (ServerWorld sw : server.getWorlds()) {
                    sw.setTimeOfDay(newTod);
                }
                lastPushedServerTod = newTod;
                ServerWorld ow = server.getOverworld();
                if (ow != null) {
                    server.getPlayerManager().sendToAll(new WorldTimeUpdateS2CPacket(
                        ow.getTime(), ow.getTimeOfDay(), ow.getGameRules().getBoolean(GameRules.DO_DAYLIGHT_CYCLE)
                    ));
                }
            });
            return true;
        }
        if (allowRemoteCmd && mc.getNetworkHandler() != null && mc.player != null && mc.player.hasPermissionLevel(2)) {
            long now = System.nanoTime();
            if (now - lastRemoteCmdNanos >= 200_000_000L) {
                lastRemoteCmdNanos = now;
                pendingRemoteTick = Long.MIN_VALUE;
                mc.getNetworkHandler().sendChatCommand("time set " + normTick);
            } else {
                pendingRemoteTick = normTick;
            }
            syncWorldTime = true;
            return true;
        }
        return false;
    }

    public void flushPendingRemoteTime() {
        long tick = pendingRemoteTick;
        if (tick == Long.MIN_VALUE) return;
        pendingRemoteTick = Long.MIN_VALUE;
        if (!isCreativePlayer()) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null || mc.getNetworkHandler() == null || mc.player == null) return;
        if (mc.getServer() != null || !mc.player.hasPermissionLevel(2)) return;
        lastRemoteCmdNanos = System.nanoTime();
        mc.getNetworkHandler().sendChatCommand("time set " + tick);
    }

    public void stopPlayCycle() {
        if (playCycle) {
            playCycle = false;
            playGeneration++;
            lastSentPlayTick = Long.MIN_VALUE;
        }
    }

    public void setSyncWorldTime(boolean enabled, ClientWorld world) {
        if (this.syncWorldTime == enabled) return;
        this.syncWorldTime = enabled;
        if (enabled) {
            stopPlayCycle();
            customMood = false;
            hasManualSunAnchor = false;
        } else if (world != null) {
            MinecraftClient mc = MinecraftClient.getInstance();
            float tickDelta = (mc != null) ? mc.getRenderTickCounter().getTickDelta(false) : 0.0f;
            float skyAngle = world.getSkyAngle(tickDelta);
            double skyRad = skyAngle * Math.PI * 2.0;
            manualSunY = (float) Math.cos(skyRad);
            manualSunX = -(float) Math.sin(skyRad);
            hasManualSunAnchor = true;
        }
        spectrumRevision++;
    }

    public void onNewSession() {
        stopPlayCycle();
        customMood = false;
        syncWorldTime = true;
        hasManualSunAnchor = false;
        testStormFront = false;
        crepuscularRays = savedCrepuscularRays;
        pendingRemoteTick = Long.MIN_VALUE;
        lastObservedMcTime = Long.MIN_VALUE;
        lastTimeWorld = null;
        randomizeCloudLayout();
    }

    public void scrubTimeNorm(float newTimeNorm, boolean allowRemoteCmd) {
        if (!isCreativePlayer()) return;
        timeNorm = clamp01(newTimeNorm);
        hasManualSunAnchor = false;
        stopPlayCycle();
        if (syncWorldTime && !setRealWorldTime(timeNormToMcTick(timeNorm), allowRemoteCmd)) {
            syncWorldTime = false;
        }
        spectrumRevision++;
    }
    public static boolean isCreativePlayer() {
        MinecraftClient mc = MinecraftClient.getInstance();
        return mc != null && mc.player != null && mc.player.isCreative();
    }

    private static float pathHash01(long key, long salt) {
        long x = (key ^ (salt * 0x9E3779B97F4A7C15L)) + 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        x ^= (x >>> 31);
        return ((x >>> 40) & 0xFFFFFFL) / 16777216.0f;
    }

    public float sampleActivePathMood(float tWedge) {
        float t = clamp01(tWedge);
        long k = activePathHalfDay ^ spectrumPathSeed;
        float y0 = 0.16f + pathHash01(k, 1L) * 0.68f;
        float y1 = 0.04f + pathHash01(k, 2L) * 0.92f;
        float y2 = 0.04f + pathHash01(k, 3L) * 0.92f;
        float y3 = 0.16f + pathHash01(k, 4L) * 0.68f;
        if (t <= 0.42f) {
            float u = smoothstep(0.0f, 0.42f, t);
            return clamp01(y0 + (y1 - y0) * u);
        } else if (t <= 0.70f) {
            float u = smoothstep(0.42f, 0.70f, t);
            return clamp01(y1 + (y2 - y1) * u);
        } else {
            float u = smoothstep(0.70f, 1.0f, t);
            return clamp01(y2 + (y3 - y2) * u);
        }
    }

    public void onNonOverworldFrame() {
        fogColorReady = false;
        activeLightningFlash = 0.0f;
        activeRainStrength = 0.0f;
        activeVanillaNight = 0.0f;
        pendingRemoteTick = Long.MIN_VALUE;
        lastObservedMcTime = Long.MIN_VALUE;
        lastTimeWorld = null;
    }

    public SkySpectrumController() {
        randomizeCloudLayout();
    }

    public void randomizeCloudLayout() {
        var rng = java.util.concurrent.ThreadLocalRandom.current();
        cloudSeedX = (rng.nextFloat() - 0.5f) * 80000.0f;
        cloudSeedZ = (rng.nextFloat() - 0.5f) * 80000.0f;
        cloudSeedHash = rng.nextFloat() * 997.0f;
        windAngleDeg = rng.nextFloat() * 360.0f;
        cloudWindSpeed = 4.5f + rng.nextFloat() * 5.0f;
        spectrumPathSeed = rng.nextLong();
        spectrumRevision++;
    }
    private long lastPlayNanos = 0L;

    public void notifySpectrumEdited() { spectrumRevision++; }
    public void cycleGiMode()          { giMode = (giMode == 0) ? 1 : 0; }
    public void cycleWetMode()         { wetMode = (wetMode + 1) % 3; }
    public void cycleWaterMode()       { waterMode = (waterMode + 1) % 3; }
    public void cycleTerrainFx()       { terrainFxMode = (terrainFxMode + 1) % 3; }
    public void cycleCloudRes()        { cloudResPreset = (cloudResPreset + 1) % 3; spectrumRevision++; }

    public void togglePlayCycle() {
        if (!isCreativePlayer()) return;
        if (playCycle) {
            stopPlayCycle();
        } else {
            playCycle = true;
            hasManualSunAnchor = false;
            playTimeNorm = timeNorm;
            playGeneration++;
            lastSentPlayTick = Long.MIN_VALUE;
        }
        lastPlayNanos = System.nanoTime();
    }

    public void randomizeSpectrum() {
        if (!isCreativePlayer()) return;
        stopPlayCycle();
        hasManualSunAnchor = false;
        timeNorm = (float) Math.random();
        spectrumMood = 0.06f + (float) Math.random() * 0.88f;
        cloudCoverage = 0.25f + (float) Math.random() * 0.62f;
        cloudSize = 0.85f + (float) Math.random() * 0.65f;
        rerollAutoRegime();
        customMood = true;
        if (syncWorldTime && !setRealWorldTime(timeNormToMcTick(timeNorm), true)) {
            syncWorldTime = false;
        }
        spectrumRevision++;
    }


    public float getCloudResScale() {
        return switch (cloudResPreset) {
            case 1 -> 0.75f;
            case 2 -> 1.00f;
            default -> 0.50f;
        };
    }

    public String getCloudResLabel() {
        return switch (cloudResPreset) {
            case 1 -> "75%";
            case 2 -> "100%";
            default -> "50%";
        };
    }

    public void rerollAutoRegime() {
        if (!isCreativePlayer()) return;
        cloudGenus = GENUS_AUTO;
        testStormFront = false;
        customMood = false;
        autoRerollCount++;
        randomizeCloudLayout();
    }

    public void toggleTestStormFront() {
        if (!isCreativePlayer()) return;
        cloudGenus = GENUS_AUTO;
        testStormFront = !testStormFront;
        spectrumRevision++;
    }

    public final Vector3f activeFogColor = new Vector3f(0.55f, 0.72f, 0.90f);
    public final Vector3f activeUnderwaterFogColor = new Vector3f(0.11f, 0.28f, 0.34f);
    public final Vector3f activeNetherFogColor = new Vector3f(0.24f, 0.04f, 0.04f);
    public boolean fogColorReady = false;
    public float activeNightFactor = 0.0f;
    public float activeTwilightDark = 0.0f;
    public float activeSunsetFactor = 0.0f;
    public float activeDuskFactor = 0.0f;
    public float activeLightningFlash = 0.0f;
    public float activeRainStrength = 0.0f;
    public float activeVanillaNight = 0.0f;

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / Math.max(e1 - e0, 1e-5f));
        return t * t * (3.0f - 2.0f * t);
    }

    /** Exact funnel half-height (0..0.5) matching expanding wedge */
    public static float funnelHalfHeight(float x) {
        float t = clamp01(x);
        float expand = smoothstep(0.02f, 0.76f, t);
        return 0.14f + 0.36f * expand;
    }

    /** Evaluates exact 2D funnel ARGB color at (x=timeNorm, y=moodNorm) using the live 7-stop wedge */
    public static int sampleFunnelArgb(float x, float y) {
        float t = clamp01(x);
        float m = clamp01(y);
        Vector3f mid = new Vector3f();
        Vector3f hor = new Vector3f();
        sampleWedge(mid, WEDGE_MID, t);
        sampleWedge(hor, WEDGE_HORIZ, t);
        Vector3f c = new Vector3f(
            mid.x * 0.58f + hor.x * 0.42f,
            mid.y * 0.58f + hor.y * 0.42f,
            mid.z * 0.58f + hor.z * 0.42f
        );
        float wedgeWidth = smoothstep(0.14f, 0.44f, t) * (1.0f - smoothstep(0.90f, 1.0f, t));
        float frameBias  = (m - 0.5f) * 2.0f;
        float satMult    = 0.94f + 0.14f * m * wedgeWidth;
        shapeSkyFrame(c, frameBias, wedgeWidth, satMult);
        int r = (int) (clamp01(c.x) * 255.0f);
        int g = (int) (clamp01(c.y) * 255.0f);
        int b = (int) (clamp01(c.z) * 255.0f);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
    public void applyPreset(String preset) {
        if (!isCreativePlayer()) return;
        stopPlayCycle();
        hasManualSunAnchor = false;
        testStormFront = false;
        customMood = true;
        switch (preset) {
            case "hazy_day" -> {
                timeNorm = 0.00f;
                spectrumMood = 0.42f;
                cloudCoverage = 0.52f;
                cloudSize = 1.10f;
                crepuscularRays = 0.58f;
                hazeDensity = 0.58f;
                cloudGenus = GENUS_AUTO;
            }
            case "overcast" -> {
                timeNorm = 0.00f;
                spectrumMood = 0.35f;
                cloudCoverage = 0.86f;
                cloudSize = 1.25f;
                crepuscularRays = 0.25f;
                hazeDensity = 0.75f;
                cloudGenus = 4;
            }
            case "golden" -> {
                timeNorm = 0.44f;
                spectrumMood = 0.38f;
                cloudCoverage = 0.56f;
                cloudSize = 1.15f;
                crepuscularRays = 0.82f;
                hazeDensity = 0.65f;
                cloudGenus = GENUS_AUTO;
            }
            case "sunset_rays" -> {
                timeNorm = 0.47f;
                spectrumMood = 0.62f;
                cloudCoverage = 0.60f;
                cloudSize = 1.20f;
                crepuscularRays = 0.95f;
                hazeDensity = 0.72f;
                cloudGenus = GENUS_AUTO;
            }
            case "dusk_break" -> {
                timeNorm = 0.62f;
                spectrumMood = 0.76f;
                cloudCoverage = 0.54f;
                cloudSize = 1.15f;
                crepuscularRays = 0.62f;
                hazeDensity = 0.68f;
                cloudGenus = GENUS_AUTO;
            }
            case "blue_hour" -> {
                timeNorm = 0.85f;
                spectrumMood = 0.52f;
                cloudCoverage = 0.48f;
                cloudSize = 1.10f;
                crepuscularRays = 0.30f;
                hazeDensity = 0.50f;
                cloudGenus = GENUS_AUTO;
            }
            case "night" -> {
                timeNorm = 1.00f;
                spectrumMood = 0.50f;
                cloudCoverage = 0.42f;
                cloudSize = 1.05f;
                crepuscularRays = 0.20f;
                hazeDensity = 0.35f;
                cloudGenus = GENUS_AUTO;
            }
        }
        if (syncWorldTime && !setRealWorldTime(timeNormToMcTick(timeNorm), true)) {
            syncWorldTime = false;
        }
        spectrumRevision++;
    }

    // 7-stop spectrum: original rich Midday/Golden/Sunset/Cobalt/Night + photographic coral-rose strictly on 0.62 pink stop
    private static final float[] WEDGE_T = { 0.00f, 0.28f, 0.46f, 0.62f, 0.76f, 0.88f, 1.00f };

    private static final float[][] WEDGE_ZENITH = {
        { 0.19f, 0.48f, 0.84f }, // Midday cerulean blue (original)
        { 0.24f, 0.39f, 0.70f }, // Late-day deepening blue (original)
        { 0.34f, 0.16f, 0.35f }, // Sunset warm plum-crimson zenith (original)
        { 0.22f, 0.23f, 0.46f }, // Pink afterglow twilight indigo-slate zenith
        { 0.06f, 0.09f, 0.32f }, // Blue hour deep ultramarine (original)
        { 0.025f, 0.048f, 0.18f }, // Deep twilight cobalt (original)
        { 0.010f, 0.016f, 0.045f } // Obsidian midnight (original)
    };

    private static final float[][] WEDGE_MID = {
        { 0.38f, 0.66f, 0.90f }, // Midday sky blue (original)
        { 0.78f, 0.53f, 0.46f }, // Warm apricot-rose bridge (original)
        { 0.86f, 0.31f, 0.20f }, // Burnt orange-vermilion (original)
        { 0.70f, 0.46f, 0.62f }, // Photographic dusty mauve-rose pink
        { 0.18f, 0.16f, 0.46f }, // Twilight royal-indigo bridge
        { 0.048f, 0.085f, 0.30f }, // Rich deep cobalt blue (original)
        { 0.018f, 0.028f, 0.072f } // Midnight navy (original)
    };

    private static final float[][] WEDGE_HORIZ = {
        { 0.67f, 0.82f, 0.94f }, // Midday bright pale blue (original)
        { 0.94f, 0.58f, 0.32f }, // Golden warm peach-orange (original)
        { 0.96f, 0.40f, 0.20f }, // Fiery sunset orange-red (original)
        { 0.90f, 0.56f, 0.61f }, // Photographic afterglow coral-rose pink
        { 0.36f, 0.25f, 0.48f }, // Dusk mauve-indigo bridge
        { 0.090f, 0.130f, 0.35f }, // Deep cobalt horizon (original)
        { 0.030f, 0.046f, 0.105f } // Dark night horizon (original)
    };

    private static final float[][] WEDGE_HWARM = {
        { 0.74f, 0.86f, 0.94f }, // Midday solar side (original)
        { 1.00f, 0.65f, 0.26f }, // Warm golden-amber glow (original)
        { 1.00f, 0.46f, 0.15f }, // Intense burnt-orange solar core (original)
        { 0.95f, 0.62f, 0.55f }, // Warm salmon-blush solar afterglow
        { 0.50f, 0.32f, 0.48f }, // Soft rose-violet afterglow
        { 0.145f, 0.145f, 0.37f }, // Indigo-cobalt trace (original)
        { 0.035f, 0.050f, 0.112f } // Night solar side (original)
    };

    private static final float[][] WEDGE_SUN = {
        { 1.00f, 0.97f, 0.90f }, // Midday sun (original)
        { 1.00f, 0.78f, 0.44f }, // Golden sun (original)
        { 1.00f, 0.56f, 0.24f }, // Fiery orange-red sun (original)
        { 0.96f, 0.58f, 0.56f }, // Soft rose-salmon afterglow
        { 0.64f, 0.40f, 0.58f }, // Violet dusk light
        { 0.38f, 0.46f, 0.76f }, // Cobalt twilight (original)
        { 0.42f, 0.54f, 0.80f }  // Moonlight (original)
    };

    private static void sampleWedge(org.joml.Vector3f out, float[][] stops, float t) {
        t = clamp01(t);
        int last = WEDGE_T.length - 1;
        if (t <= WEDGE_T[0]) {
            out.set(stops[0][0], stops[0][1], stops[0][2]);
            return;
        }
        if (t >= WEDGE_T[last]) {
            out.set(stops[last][0], stops[last][1], stops[last][2]);
            return;
        }
        for (int i = 0; i < last; i++) {
            float t0 = WEDGE_T[i];
            float t1 = WEDGE_T[i + 1];
            if (t <= t1) {
                float u = (t - t0) / Math.max(t1 - t0, 1e-4f);
                // Smooth Hermite blend between color stops for silky transitions
                float s = u * u * (3.0f - 2.0f * u);
                float[] a = stops[i];
                float[] b = stops[i + 1];
                out.set(
                    a[0] + (b[0] - a[0]) * s,
                    a[1] + (b[1] - a[1]) * s,
                    a[2] + (b[2] - a[2]) * s
                );
                return;
            }
        }
    }

    // Luminance-preserving saturation & vertical sky-frame shift inside the widening wedge
    private static void shapeSkyFrame(org.joml.Vector3f c, float frameBias, float wedgeWidth, float satMult) {
        // Upper edge of wedge (+1): deeper burnt crimson & richer purple-cobalt
        // Lower edge of wedge (-1): softer pastel peach-coral & dusty lilac
        if (Math.abs(frameBias) > 0.001f && wedgeWidth > 0.001f) {
            float amt = frameBias * wedgeWidth;
            if (amt > 0.0f) {
                c.x = clamp01(c.x * (1.0f + 0.13f * amt));
                c.y = clamp01(c.y * (1.0f - 0.22f * amt));
                c.z = clamp01(c.z * (1.0f + 0.14f * amt));
            } else {
                float low = -amt;
                float luma = c.x * 0.299f + c.y * 0.587f + c.z * 0.114f;
                c.x = clamp01(c.x + (0.96f - c.x) * 0.16f * low);
                c.y = clamp01(c.y + (0.80f - c.y) * 0.22f * low);
                c.z = clamp01(c.z * (1.0f - 0.12f * low) + (luma - c.z) * 0.08f * low);
            }
        }
        float luma = c.x * 0.299f + c.y * 0.587f + c.z * 0.114f;
        c.set(
            clamp01(luma + (c.x - luma) * satMult),
            clamp01(luma + (c.y - luma) * satMult),
            clamp01(luma + (c.z - luma) * satMult)
        );
    }

    public void apply(CloudUniforms u, ClientWorld world) {
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean creative = isCreativePlayer();
        if (!creative) {
            if (!syncWorldTime || playCycle || customMood || testStormFront || hasManualSunAnchor || cloudGenus != GENUS_AUTO || wetMode != 0
                    || Math.abs(cloudCoverage - 0.58f) > 1e-4f || Math.abs(cloudSize - 1.10f) > 1e-4f
                    || Math.abs(hazeDensity - 0.52f) > 1e-4f || Math.abs(cloudAltLow - 192.0f) > 1e-4f
                    || Math.abs(cloudDensity - 0.055f) > 1e-4f || Math.abs(crepuscularRays - savedCrepuscularRays) > 1e-4f) {
                syncWorldTime = true;
                stopPlayCycle();
                pendingRemoteTick = Long.MIN_VALUE;
                hasManualSunAnchor = false;
                testStormFront = false;
                cloudGenus = GENUS_AUTO;
                wetMode = 0;
                cloudCoverage = 0.58f;
                cloudSize = 1.10f;
                hazeDensity = 0.52f;
                cloudAltLow = 192.0f;
                cloudDensity = 0.055f;
                crepuscularRays = savedCrepuscularRays;
                customMood = false;
                spectrumRevision++;
            }
        }

        long now = System.nanoTime();
        if (playCycle && creative) {
            if (mc == null || !mc.isPaused()) {
                float dt = (lastPlayNanos == 0L) ? 0.016f : Math.min((now - lastPlayNanos) * 1e-9f, 0.1f);
                float prevNorm = playTimeNorm;
                playTimeNorm = (playTimeNorm + dt * (1.0f / 88.0f)) % 1.0f;
                timeNorm = playTimeNorm;
                if (prevNorm > 0.85f && playTimeNorm < 0.15f) spectrumRevision++;
                if (syncWorldTime && !setRealWorldTime(Math.round(timeNormToMcTickExact(playTimeNorm, false)), false, true)) {
                    syncWorldTime = false;
                }
            }
        }
        lastPlayNanos = now;
        if (pendingRemoteTick != Long.MIN_VALUE && (now - lastRemoteCmdNanos) >= 200_000_000L) {
            flushPendingRemoteTime();
        }

        // If player runs /time set or sleeps in a bed, automatically re-sync to vanilla cycle
        if (world != lastTimeWorld) {
            lastTimeWorld = world;
            lastObservedMcTime = Long.MIN_VALUE;
        }
        if (world != null) {
            long rawTod = world.getTimeOfDay();
            if (lastObservedMcTime != Long.MIN_VALUE && !playCycle) {
                if (Math.abs(rawTod - lastObservedMcTime) > 600L && syncWorldTime) {
                    customMood = false;
                    spectrumRevision++;
                }
            }
            lastObservedMcTime = rawTod;
        }

        float sunY, sunX;
        float tWedge;
        float mood = clamp01(spectrumMood);
        boolean isMorning = false;

        if (world != null) {
            float tickDelta = (mc != null) ? mc.getRenderTickCounter().getTickDelta(false) : 0.0f;
            boolean daylight = !world.getDimension().hasFixedTime() && world.getGameRules().getBoolean(GameRules.DO_DAYLIGHT_CYCLE);
            float skyAngle;
            if (playCycle && creative && syncWorldTime) {
                skyAngle = (float) vanillaSkyAngle(timeNormToMcTickExact(playTimeNorm, false));
            } else if (daylight && (mc == null || !mc.isPaused()) && !playCycle) {
                skyAngle = (float) vanillaSkyAngle(world.getTimeOfDay() + (double) clamp01(tickDelta));
            } else {
                skyAngle = world.getSkyAngle(tickDelta);
            }
            double skyRad = skyAngle * Math.PI * 2.0;
            float mcSunY = (float) Math.cos(skyRad);
            u.mcVanillaNight = clamp01(1.0f - smoothstep(-0.22f, 0.06f, mcSunY));
            u.moonPhase = world.getMoonPhase();
            activePathHalfDay = Math.floorDiv(world.getTimeOfDay() + 6000L, 12000L);

            if (syncWorldTime) {
                sunY = mcSunY;
                sunX = -(float) Math.sin(skyRad);
                isMorning = (skyAngle >= 0.5f);

                // Sync spectrum strictly to vanilla sunset -> full night (~11980 to ~13750, sunY +0.22 -> -0.27)
                if (sunY >= 0.22f) {
                    tWedge = 0.0f;
                } else if (sunY >= 0.11f) {
                    float f = (0.22f - sunY) / 0.11f;
                    tWedge = f * 0.30f; // Sunset start (~11980) -> Golden Hour
                } else if (sunY >= 0.0f) {
                    float f = (0.11f - sunY) / 0.11f;
                    tWedge = 0.30f + f * 0.19f; // Golden -> Fiery Sunset (sun crosses horizon at 0.49)
                } else if (sunY >= -0.035f) {
                    float f = (-sunY) / 0.035f;
                    tWedge = 0.49f + f * 0.04f; // Sun dips cleanly below horizon before pink stage
                } else if (sunY >= -0.15f) {
                    float f = (-0.035f - sunY) / 0.115f;
                    tWedge = 0.53f + f * 0.23f; // Afterglow Crimson-Pink / Coral -> Violet Dusk
                } else if (sunY >= -0.215f) {
                    float f = (-0.15f - sunY) / 0.065f;
                    tWedge = 0.76f + f * 0.12f; // Deep Cobalt Blue Hour
                } else {
                    float f = clamp01((-0.215f - sunY) / 0.055f);
                    tWedge = 0.88f + f * 0.12f; // Full Vanilla Night at sunY <= -0.27 (~13750)
                }
                timeNorm = clamp01(tWedge);
                if (!customMood) {
                    mood = sampleActivePathMood(tWedge);
                    spectrumMood = mood;
                }
            } else {
                tWedge = clamp01(timeNorm);
                if (hasManualSunAnchor) {
                    sunY = manualSunY;
                    sunX = manualSunX;
                } else {
                    // Manual wedge elevation: sun sets cleanly at 0.49..0.515, BEFORE the pink/magenta stage (0.53..0.68)
                    float elevDeg;
                    if (tWedge <= 0.49f) {
                        elevDeg = 68.0f * (1.0f - (tWedge / 0.49f));
                    } else if (tWedge <= 0.52f) {
                        elevDeg = -2.2f * ((tWedge - 0.49f) / 0.03f);
                    } else if (tWedge <= 0.72f) {
                        elevDeg = -2.2f - 7.3f * ((tWedge - 0.52f) / 0.20f);
                    } else {
                        elevDeg = -9.5f - 20.5f * ((tWedge - 0.72f) / 0.28f);
                    }
                    double rad = Math.toRadians(elevDeg);
                    sunY = (float) Math.sin(rad);
                    sunX = -(float) Math.cos(rad);
                }
            }
        } else {
            u.mcVanillaNight = 0.0f;
            u.moonPhase = 0;
            tWedge = clamp01(timeNorm);
            double rad = Math.toRadians(68.0f - tWedge * 100.0f);
            sunY = (float) Math.sin(rad);
            sunX = -(float) Math.cos(rad);
        }

        // Factor curves aligned to the 7-stop wedge (for clouds, water, terrain IBL & godrays)
        float golden  = smoothstep(0.16f, 0.38f, tWedge) * (1.0f - smoothstep(0.50f, 0.64f, tWedge));
        float dusk    = smoothstep(0.46f, 0.58f, tWedge) * (1.0f - smoothstep(0.74f, 0.86f, tWedge));
        float twiDark = smoothstep(0.56f, 0.92f, tWedge);
        float night   = smoothstep(0.84f, 0.97f, tWedge);

        u.sunDir.set(sunX, sunY, 0.36f).normalize();
        u.manualSpectrum  = syncWorldTime ? 0.0f : 1.0f;
        u.sunsetFactor    = clamp01(golden);
        u.duskFactor      = clamp01(dusk * (isMorning ? 0.65f : 1.0f));
        u.twilightDark    = clamp01(twiDark);
        u.nightFactor     = clamp01(night);
        u.spectrumMood    = mood;
        u.cloudSizeMult   = cloudSize;
        u.crepuscularRays = crepuscularRays;
        u.hazeDensity     = hazeDensity;
        u.cloudCoverage   = cloudCoverage;
        u.cloudDensity    = cloudDensity;
        u.cloudAltLow     = cloudAltLow;
        u.cloudWindSpeed  = cloudWindSpeed;
        u.cloudGenus      = cloudGenus;
        u.cloudSeedX      = cloudSeedX;
        u.cloudSeedZ      = cloudSeedZ;
        u.cloudSeedHash   = cloudSeedHash;
        double wRad = Math.toRadians(windAngleDeg);
        u.windDirX = (float) Math.cos(wRad);
        u.windDirZ = (float) Math.sin(wRad);

        // Sample the 7-stop wedge directly for Zenith, Mid, Horizon, Warm Horizon, & Sun
        // Slightly lead Zenith and lag Horizon Warm so sky gradients flow organically like the drawing!
        float tZen   = clamp01(tWedge + 0.03f * smoothstep(0.18f, 0.78f, tWedge) * (1.0f - night));
        float tWarm  = clamp01(tWedge - 0.035f * smoothstep(0.22f, 0.76f, tWedge) * (1.0f - night));
        sampleWedge(u.skyZenith,      WEDGE_ZENITH, tZen);
        sampleWedge(u.skyMid,         WEDGE_MID,    tWedge);
        sampleWedge(u.skyHorizon,     WEDGE_HORIZ,  tWedge);
        sampleWedge(u.skyHorizonWarm, WEDGE_HWARM,  tWarm);
        sampleWedge(u.sunColor,       WEDGE_SUN,    tWedge);

        // Apply vertical "sky frame" Mood positioning + tasteful ACES-friendly saturation
        float wedgeWidth = smoothstep(0.14f, 0.44f, tWedge) * (1.0f - smoothstep(0.90f, 1.0f, tWedge));
        float frameBias  = (mood - 0.5f) * 2.0f * (1.0f - 0.45f * dusk);
        float satMult    = (0.94f + 0.14f * mood * wedgeWidth) - 0.06f * dusk;

        shapeSkyFrame(u.skyZenith,      frameBias, wedgeWidth, satMult);
        shapeSkyFrame(u.skyMid,         frameBias, wedgeWidth, satMult * 1.02f);
        shapeSkyFrame(u.skyHorizon,     frameBias, wedgeWidth, satMult);
        shapeSkyFrame(u.skyHorizonWarm, frameBias, wedgeWidth, satMult * 1.04f);
    }
}