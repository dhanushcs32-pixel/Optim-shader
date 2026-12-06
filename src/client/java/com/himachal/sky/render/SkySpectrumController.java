package com.himachal.sky.render;

import net.minecraft.client.world.ClientWorld;
import org.joml.Vector3f;

/**
 * Himachal Real-Time 2D Funnel Sky Spectrum Controller:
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
    public float timeHours = 12.2f;       // Derived 0..24h display clock
    public float cloudCoverage = 0.58f;   // 0..1
    public float cloudSize = 1.10f;       // 0.60..1.80x
    public float crepuscularRays = 0.72f; // 0..1 (sky-only cloud-gap sunbeams)
    public float cloudDensity = 0.055f;   // 0.01..0.12
    public float hazeDensity = 0.52f;     // 0..1
    public float cloudAltLow = 192.0f;    // 128..420
    public float cloudWindSpeed = 6.5f;   // 0..25
    public int cloudGenus = GENUS_AUTO;
    public int autoRerollCount = 0;
    public String activeRegimeName = "Fair Cumulus + Cirrus";
    public boolean testStormFront = false;
    public int cloudResPreset = 1;        // 0 = 55%, 1 = 75%, 2 = 100%
    public int terrainFxMode = 0;         // 0 = Cloud+AO+RT, 1 = Cloud Only, 2 = OFF
    public int waterMode = 0;             // 0 = Beas+SSR, 1 = Fast, 2 = Vanilla
    public int giMode = 1;                // 0 = OFF, 1 = SSGI ON
    public int wetMode = 0;               // 0 = Auto, 1 = Force Wet, 2 = Dry

    public int spectrumRevision = 0;      // Bumps on UI drag/preset so cloud TAA responds immediately
    public float cloudSeedX = 0.0f;
    public float cloudSeedZ = 0.0f;
    public float cloudSeedHash = 0.0f;
    public float windAngleDeg = 112.0f;
    private long lastObservedMcTime = Long.MIN_VALUE;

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
        playCycle = !playCycle;
        if (playCycle) syncWorldTime = false;
        lastPlayNanos = System.nanoTime();
    }

    public void randomizeSpectrum() {
        syncWorldTime = false;
        playCycle = false;
        timeNorm = (float) Math.random();
        spectrumMood = 0.15f + (float) Math.random() * 0.78f;
        cloudCoverage = 0.25f + (float) Math.random() * 0.62f;
        cloudSize = 0.85f + (float) Math.random() * 0.65f;
        rerollAutoRegime();
        spectrumRevision++;
    }

    public String getWaterLabel() {
        return switch (waterMode) {
            case 1 -> "Fast";
            case 2 -> "Vanilla";
            default -> "Beas+SSR";
        };
    }

    public String getTerrainFxLabel() {
        return switch (terrainFxMode) {
            case 1 -> "Cloud";
            case 2 -> "OFF";
            default -> "Full";
        };
    }

    public float getCloudResScale() {
        return switch (cloudResPreset) {
            case 1 -> 0.75f;
            case 2 -> 1.00f;
            default -> 0.55f;
        };
    }

    public String getCloudResLabel() {
        return switch (cloudResPreset) {
            case 1 -> "75%";
            case 2 -> "100%";
            default -> "55%";
        };
    }

    public void rerollAutoRegime() {
        cloudGenus = GENUS_AUTO;
        autoRerollCount++;
        randomizeCloudLayout();
    }

    public void toggleTestStormFront() {
        cloudGenus = GENUS_AUTO;
        testStormFront = !testStormFront;
        spectrumRevision++;
    }

    public final Vector3f activeFogColor = new Vector3f(0.55f, 0.72f, 0.90f);
    public boolean fogColorReady = false;

    // 2D Funnel Spectrum Palette Anchors (sRGB)
    private static final Vector3f DAY_ZENITH   = new Vector3f(0.24f, 0.49f, 0.84f);
    private static final Vector3f DAY_MID      = new Vector3f(0.49f, 0.69f, 0.90f);
    private static final Vector3f DAY_HORIZ    = new Vector3f(0.75f, 0.85f, 0.94f);
    private static final Vector3f DAY_HWARM    = new Vector3f(0.82f, 0.89f, 0.95f);
    private static final Vector3f DAY_SUN      = new Vector3f(1.00f, 0.96f, 0.88f);

    private static final Vector3f GOLD_ZENITH  = new Vector3f(0.28f, 0.36f, 0.58f);
    private static final Vector3f GOLD_MID     = new Vector3f(0.88f, 0.54f, 0.34f);
    private static final Vector3f GOLD_HORIZ   = new Vector3f(1.00f, 0.68f, 0.30f);
    private static final Vector3f GOLD_HWARM   = new Vector3f(1.00f, 0.80f, 0.36f);
    private static final Vector3f GOLD_SUN     = new Vector3f(1.00f, 0.66f, 0.24f);

    private static final Vector3f DUSK_ZENITH  = new Vector3f(0.14f, 0.08f, 0.24f);
    private static final Vector3f DUSK_MID     = new Vector3f(0.44f, 0.19f, 0.37f);
    private static final Vector3f DUSK_HORIZ   = new Vector3f(0.76f, 0.30f, 0.44f);
    private static final Vector3f DUSK_HWARM   = new Vector3f(0.86f, 0.38f, 0.40f);
    private static final Vector3f DUSK_SUN     = new Vector3f(0.84f, 0.36f, 0.48f);

    private static final Vector3f BLUE_ZENITH  = new Vector3f(0.06f, 0.09f, 0.20f);
    private static final Vector3f BLUE_MID     = new Vector3f(0.11f, 0.16f, 0.32f);
    private static final Vector3f BLUE_HORIZ   = new Vector3f(0.20f, 0.22f, 0.38f);
    private static final Vector3f BLUE_HWARM   = new Vector3f(0.36f, 0.24f, 0.38f);
    private static final Vector3f BLUE_SUN     = new Vector3f(0.44f, 0.50f, 0.72f);
    private static final Vector3f NIGHT_ZENITH = new Vector3f(0.042f, 0.068f, 0.148f);
    private static final Vector3f NIGHT_MID    = new Vector3f(0.070f, 0.110f, 0.210f);
    private static final Vector3f NIGHT_HORIZ  = new Vector3f(0.090f, 0.130f, 0.220f);
    private static final Vector3f NIGHT_HWARM  = new Vector3f(0.125f, 0.162f, 0.255f);
    private static final Vector3f NIGHT_SUN    = new Vector3f(0.48f, 0.58f, 0.82f);

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / Math.max(e1 - e0, 1e-5f));
        return t * t * (3.0f - 2.0f * t);
    }

    private static void mix3(Vector3f out, Vector3f a, Vector3f b, float t) {
        out.set(
            a.x + (b.x - a.x) * t,
            a.y + (b.y - a.y) * t,
            a.z + (b.z - a.z) * t
        );
    }

    /** Exact funnel half-height (0..0.5) matching image_e9b46a.png expanding wedge */
    public static float funnelHalfHeight(float x) {
        float t = clamp01(x);
        float expand = smoothstep(0.02f, 0.76f, t);
        return 0.14f + 0.36f * expand;
    }

    /** Evaluates exact 2D funnel ARGB color at (x=timeNorm, y=moodNorm) matching image_e9b46a.png */
    public static int sampleFunnelArgb(float x, float y) {
        float t = clamp01(x);
        float m = clamp01(y);

        Vector3f top = new Vector3f();
        Vector3f bot = new Vector3f();

        if (t < 0.32f) {
            float f = t / 0.32f;
            mix3(top, new Vector3f(0.76f, 0.84f, 0.90f), new Vector3f(0.95f, 0.82f, 0.56f), f);
            mix3(bot, new Vector3f(0.72f, 0.80f, 0.86f), new Vector3f(0.92f, 0.68f, 0.46f), f);
        } else if (t < 0.50f) {
            // Golden peak transitioning into Sunset Rays (starts deepening right after ~0.46)
            float f = (t - 0.32f) / 0.18f;
            mix3(top, new Vector3f(0.95f, 0.82f, 0.56f), new Vector3f(0.94f, 0.50f, 0.24f), f);
            mix3(bot, new Vector3f(0.92f, 0.68f, 0.46f), new Vector3f(0.84f, 0.26f, 0.34f), f);
        } else if (t < 0.68f) {
            // Post-Golden progressive darkening through crimson-rose into deep twilight plum
            float f = (t - 0.50f) / 0.18f;
            mix3(top, new Vector3f(0.94f, 0.50f, 0.24f), new Vector3f(0.42f, 0.22f, 0.44f), f);
            mix3(bot, new Vector3f(0.84f, 0.26f, 0.34f), new Vector3f(0.46f, 0.13f, 0.34f), f);
        } else if (t < 0.84f) {
            // Deep Blue Hour twilight
            float f = (t - 0.68f) / 0.16f;
            mix3(top, new Vector3f(0.42f, 0.22f, 0.44f), new Vector3f(0.11f, 0.15f, 0.30f), f);
            mix3(bot, new Vector3f(0.46f, 0.13f, 0.34f), new Vector3f(0.09f, 0.08f, 0.22f), f);
        } else {
            // Deep Night
            float f = (t - 0.84f) / 0.16f;
            mix3(top, new Vector3f(0.11f, 0.15f, 0.30f), new Vector3f(0.03f, 0.045f, 0.095f), f);
            mix3(bot, new Vector3f(0.09f, 0.08f, 0.22f), new Vector3f(0.02f, 0.025f, 0.065f), f);
        }

        Vector3f c = new Vector3f();
        mix3(c, top, bot, m);
        int r = (int) (clamp01(c.x) * 255.0f);
        int g = (int) (clamp01(c.y) * 255.0f);
        int b = (int) (clamp01(c.z) * 255.0f);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
    public void applyPreset(String preset) {
        syncWorldTime = false;
        playCycle = false;
        switch (preset) {
            case "hazy_day" -> {
                timeNorm = 0.06f;
                spectrumMood = 0.42f;
                cloudCoverage = 0.52f;
                cloudSize = 1.10f;
                crepuscularRays = 0.58f;
                hazeDensity = 0.58f;
                cloudGenus = GENUS_AUTO;
            }
            case "overcast" -> {
                timeNorm = 0.18f;
                spectrumMood = 0.35f;
                cloudCoverage = 0.86f;
                cloudSize = 1.25f;
                crepuscularRays = 0.25f;
                hazeDensity = 0.75f;
                cloudGenus = 4; // Stratus overcast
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
                timeNorm = 0.58f;
                spectrumMood = 0.62f;
                cloudCoverage = 0.60f;
                cloudSize = 1.20f;
                crepuscularRays = 0.95f;
                hazeDensity = 0.72f;
                cloudGenus = GENUS_AUTO;
            }
            case "dusk_break" -> {
                timeNorm = 0.72f;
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
                timeNorm = 0.98f;
                spectrumMood = 0.50f;
                cloudCoverage = 0.42f;
                cloudSize = 1.05f;
                crepuscularRays = 0.20f;
                hazeDensity = 0.35f;
                cloudGenus = GENUS_AUTO;
            }
        }
        spectrumRevision++;
    }

    public void apply(CloudUniforms u, ClientWorld world) {
        long now = System.nanoTime();
        if (playCycle) {
            float dt = (lastPlayNanos == 0L) ? 0.016f : Math.min((now - lastPlayNanos) * 1e-9f, 0.1f);
            timeNorm = (timeNorm + dt * 0.022f) % 1.0f;
            syncWorldTime = false;
        }
        lastPlayNanos = now;

        // If player runs /time set or sleeps in a bed, automatically re-sync to vanilla cycle
        if (world != null) {
            long rawTod = world.getTimeOfDay();
            if (lastObservedMcTime != Long.MIN_VALUE && !syncWorldTime && !playCycle) {
                if (Math.abs(rawTod - lastObservedMcTime) > 80L) {
                    syncWorldTime = true;
                }
            }
            lastObservedMcTime = rawTod;
        }

        float sunY, sunX;
        float golden, dusk, blueHour, night, twiDark;
        float mood = clamp01(spectrumMood);

        if (world != null) {
            long mcTicks = Math.floorMod(world.getTimeOfDay(), 24000L);
            float mcSunY = (float) Math.sin((mcTicks / 24000.0) * Math.PI * 2.0);
            u.mcVanillaNight = clamp01(1.0f - smoothstep(-0.16f, 0.08f, mcSunY));
            u.moonPhase = world.getMoonPhase();

            if (syncWorldTime) {
                timeHours = ((mcTicks / 1000.0f) + 6.0f) % 24.0f;
                double ang = (mcTicks / 24000.0) * Math.PI * 2.0;
                sunY = (float) Math.sin(ang);
                sunX = (float) Math.cos(ang);

                boolean isEvening = (mcTicks >= 6000L && mcTicks < 18000L);
                // 1:1 vanilla Minecraft diurnal mapping (crisp golden sunrise, bright day, golden->rose sunset, full night by 13300)
                if (!isEvening) {
                    // Morning / Dawn (18000 -> 24000 -> 6000)
                    golden   = smoothstep(-0.14f, 0.06f, sunY) * (1.0f - smoothstep(0.18f, 0.42f, sunY));
                    dusk     = smoothstep(-0.18f, -0.02f, sunY) * (1.0f - smoothstep(0.06f, 0.22f, sunY)) * 0.35f;
                    blueHour = smoothstep(-0.28f, -0.14f, sunY) * (1.0f - smoothstep(-0.08f, 0.04f, sunY));
                    night    = 1.0f - smoothstep(-0.24f, -0.08f, sunY);
                    twiDark  = 1.0f - smoothstep(-0.20f, 0.14f, sunY);
                } else {
                    // Afternoon -> Sunset -> Dusk -> Night (6000 -> 18000)
                    golden   = (1.0f - smoothstep(0.12f, 0.42f, sunY)) * smoothstep(-0.14f, 0.06f, sunY);
                    dusk     = (1.0f - smoothstep(-0.04f, 0.14f, sunY)) * smoothstep(-0.24f, -0.08f, sunY);
                    blueHour = (1.0f - smoothstep(-0.14f, -0.02f, sunY)) * smoothstep(-0.30f, -0.16f, sunY);
                    night    = 1.0f - smoothstep(-0.26f, -0.10f, sunY);
                    twiDark  = 1.0f - smoothstep(-0.22f, 0.12f, sunY);
                }
                timeNorm = clamp01(night * 0.96f + blueHour * 0.80f + dusk * 0.66f + golden * 0.42f);
            } else {
                float t = clamp01(timeNorm);
                float elevDeg = (t < 0.62f)
                    ? (68.0f - (t / 0.62f) * 65.0f)
                    : (3.0f - ((t - 0.62f) / 0.38f) * 35.0f);
                double rad = Math.toRadians(elevDeg);
                sunY = (float) Math.sin(rad);
                sunX = -(float) Math.cos(rad);
                timeHours = (12.0f + t * 10.5f) % 24.0f;

                golden   = smoothstep(0.20f, 0.43f, t) * (1.0f - smoothstep(0.54f, 0.68f, t));
                dusk     = smoothstep(0.46f, 0.64f, t) * (1.0f - smoothstep(0.76f, 0.88f, t));
                blueHour = smoothstep(0.68f, 0.82f, t) * (1.0f - smoothstep(0.89f, 0.96f, t));
                night    = smoothstep(0.78f, 0.94f, t);
                twiDark  = smoothstep(0.45f, 0.88f, t);
            }
        } else {
            u.mcVanillaNight = 0.0f;
            u.moonPhase = 0;
            float t = clamp01(timeNorm);
            double rad = Math.toRadians(68.0f - t * 100.0f);
            sunY = (float) Math.sin(rad);
            sunX = -(float) Math.cos(rad);
            timeHours = (12.0f + t * 10.5f) % 24.0f;
            golden   = smoothstep(0.20f, 0.43f, t) * (1.0f - smoothstep(0.54f, 0.68f, t));
            dusk     = smoothstep(0.46f, 0.64f, t) * (1.0f - smoothstep(0.76f, 0.88f, t));
            blueHour = smoothstep(0.68f, 0.82f, t) * (1.0f - smoothstep(0.89f, 0.96f, t));
            night    = smoothstep(0.78f, 0.94f, t);
            twiDark  = smoothstep(0.45f, 0.88f, t);
        }

        u.sunDir.set(sunX, sunY, 0.36f).normalize();
        u.manualSpectrum  = syncWorldTime ? 0.0f : 1.0f;
        u.sunsetFactor    = clamp01(golden);
        u.duskFactor      = clamp01(dusk * (0.72f + 0.48f * mood));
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

        mix3(u.skyZenith, DAY_ZENITH, GOLD_ZENITH, u.sunsetFactor);
        mix3(u.skyMid, DAY_MID, GOLD_MID, u.sunsetFactor);
        mix3(u.skyHorizon, DAY_HORIZ, GOLD_HORIZ, u.sunsetFactor);
        mix3(u.skyHorizonWarm, DAY_HWARM, GOLD_HWARM, u.sunsetFactor);
        mix3(u.sunColor, DAY_SUN, GOLD_SUN, u.sunsetFactor);

        float moodPush = clamp01((mood - 0.35f) * 1.15f) * Math.max(u.sunsetFactor, dusk);
        u.skyMid.set(
            Math.min(1.0f, u.skyMid.x + 0.06f * moodPush),
            Math.max(0.0f, u.skyMid.y - 0.10f * moodPush),
            Math.min(1.0f, u.skyMid.z + 0.16f * moodPush)
        );
        u.skyHorizon.set(
            Math.min(1.0f, u.skyHorizon.x + 0.04f * moodPush),
            Math.max(0.0f, u.skyHorizon.y - 0.12f * moodPush),
            Math.min(1.0f, u.skyHorizon.z + 0.22f * moodPush)
        );

        mix3(u.skyZenith, u.skyZenith, DUSK_ZENITH, clamp01(dusk));
        mix3(u.skyMid, u.skyMid, DUSK_MID, clamp01(dusk));
        mix3(u.skyHorizon, u.skyHorizon, DUSK_HORIZ, clamp01(dusk));
        mix3(u.skyHorizonWarm, u.skyHorizonWarm, DUSK_HWARM, clamp01(dusk));
        mix3(u.sunColor, u.sunColor, DUSK_SUN, clamp01(dusk));

        mix3(u.skyZenith, u.skyZenith, BLUE_ZENITH, blueHour);
        mix3(u.skyMid, u.skyMid, BLUE_MID, blueHour);
        mix3(u.skyHorizon, u.skyHorizon, BLUE_HORIZ, blueHour);
        mix3(u.skyHorizonWarm, u.skyHorizonWarm, BLUE_HWARM, blueHour);
        mix3(u.sunColor, u.sunColor, BLUE_SUN, blueHour);

        mix3(u.skyZenith, u.skyZenith, NIGHT_ZENITH, u.nightFactor);
        mix3(u.skyMid, u.skyMid, NIGHT_MID, u.nightFactor);
        mix3(u.skyHorizon, u.skyHorizon, NIGHT_HORIZ, u.nightFactor);
        mix3(u.skyHorizonWarm, u.skyHorizonWarm, NIGHT_HWARM, u.nightFactor);
        mix3(u.sunColor, u.sunColor, NIGHT_SUN, u.nightFactor);
    }
}