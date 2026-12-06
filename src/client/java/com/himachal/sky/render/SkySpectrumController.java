package com.himachal.sky.render;

import net.minecraft.client.world.ClientWorld;
import org.joml.Vector3f;

/**
 * Diurnal sky spectrum & cloud mood controller (ported from sky_spectrum.js).
 */
public class SkySpectrumController {
    public static final String[] GENUS_NAMES = {
        "Cumulus",
        "Cumulus Congestus",
        "Cumulonimbus",
        "Lenticular",
        "Stratocumulus",
        "Stratus",
        "Nimbostratus",
        "Altocumulus",
        "Altostratus",
        "Cirrocumulus",
        "Cirrostratus (22 Halo)",
        "Cirrus",
        "Realistic Weather (Auto)"
    };

    public boolean syncWorldTime = true;
    public float timeHours = 12.0f;      // 0..24 (6 = sunrise, 12 = noon, 18 = sunset)
    public float cloudCoverage = 0.52f;  // 0..1
    public float cloudDensity = 0.055f;  // 0.01..0.12
    public float hazeDensity = 0.55f;    // 0..1
    public float cloudAltLow = 192.0f;   // 128..420 (vanilla = 192)
    public float cloudWindSpeed = 6.5f;  // 0..25
    public int cloudGenus = 12;          // Default: Realistic Weather (Auto)
    public int autoRerollCount = 0;      // Increments to force a new multi-layer Auto regime
    public String activeRegimeName = "Fair Cumulus + Cirrus";

    public void rerollAutoRegime() {
        cloudGenus = 12;
        autoRerollCount++;
    }

    // Live horizon fog color synchronized with BackgroundRendererMixin (sRGB)
    public final Vector3f activeFogColor = new Vector3f(0.55f, 0.72f, 0.90f);
    public boolean fogColorReady = false;

    // Palette anchors (sRGB)
    private static final Vector3f DAY_ZENITH   = new Vector3f(0.28f, 0.52f, 0.82f);
    private static final Vector3f DAY_MID      = new Vector3f(0.50f, 0.68f, 0.87f);
    private static final Vector3f DAY_HORIZ    = new Vector3f(0.73f, 0.83f, 0.92f);
    private static final Vector3f DAY_HWARM    = new Vector3f(0.78f, 0.86f, 0.93f);
    private static final Vector3f DAY_SUN      = new Vector3f(1.00f, 0.96f, 0.88f);

    private static final Vector3f GOLD_ZENITH  = new Vector3f(0.20f, 0.30f, 0.54f);
    private static final Vector3f GOLD_MID     = new Vector3f(0.56f, 0.45f, 0.52f);
    private static final Vector3f GOLD_HORIZ   = new Vector3f(0.88f, 0.56f, 0.38f);
    private static final Vector3f GOLD_HWARM   = new Vector3f(1.00f, 0.66f, 0.32f);
    private static final Vector3f GOLD_SUN     = new Vector3f(1.00f, 0.68f, 0.36f);

    private static final Vector3f NIGHT_ZENITH = new Vector3f(0.06f, 0.09f, 0.18f);
    private static final Vector3f NIGHT_MID    = new Vector3f(0.10f, 0.15f, 0.27f);
    private static final Vector3f NIGHT_HORIZ  = new Vector3f(0.12f, 0.17f, 0.27f);
    private static final Vector3f NIGHT_HWARM  = new Vector3f(0.16f, 0.20f, 0.30f);
    private static final Vector3f NIGHT_SUN    = new Vector3f(0.45f, 0.55f, 0.78f);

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

    public void applyPreset(String preset) {
        syncWorldTime = false;
        switch (preset) {
            case "midday" -> {
                timeHours = 12.5f;
                cloudCoverage = 0.48f;
                cloudDensity = 0.055f;
                hazeDensity = 0.45f;
                cloudAltLow = 192.0f;
            }
            case "golden" -> {
                timeHours = 17.65f;
                cloudCoverage = 0.54f;
                cloudDensity = 0.058f;
                hazeDensity = 0.72f;
                cloudAltLow = 192.0f;
            }
            case "overcast" -> {
                timeHours = 14.0f;
                cloudCoverage = 0.80f;
                cloudDensity = 0.068f;
                hazeDensity = 0.82f;
                cloudAltLow = 176.0f;
            }
            case "night" -> {
                timeHours = 22.5f;
                cloudCoverage = 0.42f;
                cloudDensity = 0.048f;
                hazeDensity = 0.35f;
                cloudAltLow = 192.0f;
            }
        }
    }

    public void apply(CloudUniforms u, ClientWorld world) {
        if (syncWorldTime && world != null) {
            long ticks = Math.floorMod(world.getTimeOfDay(), 24000L);
            timeHours = ((ticks / 1000.0f) + 6.0f) % 24.0f;
        }

        // Solar arc: 6:00 = east horizon, 12:00 = zenith-ish, 18:00 = west horizon
        double angle = ((timeHours - 6.0) / 24.0) * Math.PI * 2.0;
        float sunY = (float) Math.sin(angle);
        float sunX = (float) Math.cos(angle);
        float sunZ = 0.38f;
        u.sunDir.set(sunX, sunY, sunZ).normalize();

        // Sunset/sunrise band peaks when sunY is near 0.0..0.18
        float sunset = (1.0f - smoothstep(0.05f, 0.34f, sunY)) * smoothstep(-0.14f, 0.04f, sunY);
        float night = 1.0f - smoothstep(-0.14f, 0.05f, sunY);

        u.sunsetFactor = clamp01(sunset);
        u.nightFactor = clamp01(night);
        u.hazeDensity = hazeDensity;
        u.cloudCoverage = cloudCoverage;
        u.cloudDensity = cloudDensity;
        u.cloudAltLow = cloudAltLow;
        u.cloudWindSpeed = cloudWindSpeed;
        u.cloudGenus = cloudGenus;
        // Per-genus physical vertical depth anchored at Y=192
        u.cloudThick = switch (cloudGenus) {
            case 1 -> 340.0f;  // Cumulus Congestus: tall cauliflower turrets
            case 2 -> 500.0f;  // Cumulonimbus: giant thunderhead + anvil top
            case 3 -> 220.0f;  // Lenticular: stacked smooth saucer lenses
            case 4 -> 105.0f;  // Stratocumulus: rolling low bumpy deck
            case 5 -> 85.0f;   // Stratus: soft uniform overcast layer
            case 6 -> 190.0f;  // Nimbostratus: dark storm deck + rain curtain
            case 0 -> 165.0f;  // Cumulus: classic fluffy fair-weather puffs
            default -> 120.0f; // High/Mid 2D layers (7..11)
        };

        // Blend Day -> Golden -> Night
        mix3(u.skyZenith, DAY_ZENITH, GOLD_ZENITH, u.sunsetFactor);
        mix3(u.skyMid, DAY_MID, GOLD_MID, u.sunsetFactor);
        mix3(u.skyHorizon, DAY_HORIZ, GOLD_HORIZ, u.sunsetFactor);
        mix3(u.skyHorizonWarm, DAY_HWARM, GOLD_HWARM, u.sunsetFactor);
        mix3(u.sunColor, DAY_SUN, GOLD_SUN, u.sunsetFactor);

        mix3(u.skyZenith, u.skyZenith, NIGHT_ZENITH, u.nightFactor);
        mix3(u.skyMid, u.skyMid, NIGHT_MID, u.nightFactor);
        mix3(u.skyHorizon, u.skyHorizon, NIGHT_HORIZ, u.nightFactor);
        mix3(u.skyHorizonWarm, u.skyHorizonWarm, NIGHT_HWARM, u.nightFactor);
        mix3(u.sunColor, u.sunColor, NIGHT_SUN, u.nightFactor);
    }
}
