package com.himachal.sky.render;

import org.joml.Vector3f;

/**
 * CPU-side precomputed atmospheric & volumetric cloud uniforms
 * (ported from cloud_field_uniforms.js, scaled to Minecraft world units).
 */
public class CloudUniforms {
    public final Vector3f sunDir = new Vector3f(0.55f, 0.62f, 0.56f).normalize();
    public final Vector3f skyZenith = new Vector3f(0.35f, 0.56f, 0.81f);
    public final Vector3f skyMid = new Vector3f(0.54f, 0.70f, 0.86f);
    public final Vector3f skyHorizon = new Vector3f(0.73f, 0.83f, 0.91f);
    public final Vector3f skyHorizonWarm = new Vector3f(0.76f, 0.85f, 0.92f);
    public final Vector3f sunColor = new Vector3f(1.0f, 0.96f, 0.87f);

    public float sunsetFactor = 0.0f;
    public float nightFactor = 0.0f;
    public float hazeDensity = 0.55f;

    // Normal Minecraft 1.21.1 cloud altitude (Y = 192)
    public float cloudAltLow = 192.0f;
    public float cloudThick = 144.0f;
    public float cloudCoverage = 0.52f;
    public float cloudDensity = 0.095f;
    public float cloudWindSpeed = 6.5f;
    // 0 = Cumulus, 1 = Cumulus Congestus (towering), 2 = Stratocumulus, 3 = Altocumulus
    public int cloudGenus = 0;

    // Verified JangaFX Cumulus VDB constants from cumulus_hero_128.json
    public final Vector3f heroScaleMeters = new Vector3f(289.75f, 151.52f, 420.0f);
    public float heroDensityBase = 0.16f;
    public float heroCellSize = 820.0f;

    // Multi-layer meteorological weather regime state (from CloudWeatherSystem)
    public int lowGenus = 0;
    public float lowAlt = 210.0f;
    public float lowCov = 0.44f;
    public int midGenus = 7;
    public float midAlt = 640.0f;
    public float midOp = 0.16f;
    public int highGenus = 11;
    public float highAlt = 1320.0f;
    public float highOp = 0.38f;
    public float stormDarken = 0.0f;

    // Precomputed linear lighting & wind state
    private final Vector3f sunLin = new Vector3f();
    private final Vector3f ambientLin = new Vector3f();
    private float windOffsetX = 0.0f;
    private float windOffsetZ = 0.0f;
    private float timeSec = 0.0f;

    private static float toLinear(float c) {
        return (float) Math.pow(Math.max(c, 0.0f), 2.2);
    }

    public void syncPrecompute(float elapsedSeconds) {
        this.timeSec = elapsedSeconds;
        sunDir.normalize();

        sunLin.set(
            toLinear(sunColor.x),
            toLinear(sunColor.y),
            toLinear(sunColor.z)
        );

        // Cool zenith-weighted ambient so cloud undersides stay crisp blue-indigo instead of muddy brown
        ambientLin.set(
            toLinear(skyZenith.x * 0.68f + skyMid.x * 0.32f),
            toLinear(skyZenith.y * 0.68f + skyMid.y * 0.32f),
            toLinear(skyZenith.z * 0.68f + skyMid.z * 0.32f)
        );

        windOffsetX = elapsedSeconds * cloudWindSpeed;
        windOffsetZ = elapsedSeconds * cloudWindSpeed * 0.38f;
    }

    public void upload(SkyShaderProgram shader, float camX, float camY, float camZ) {
        shader.setUniform3f("uSunDir", sunDir.x, sunDir.y, sunDir.z);
        shader.setUniform3f("uSkyZenith", skyZenith.x, skyZenith.y, skyZenith.z);
        shader.setUniform3f("uSkyMid", skyMid.x, skyMid.y, skyMid.z);
        shader.setUniform3f("uSkyHorizon", skyHorizon.x, skyHorizon.y, skyHorizon.z);
        shader.setUniform3f("uSkyHorizonWarm", skyHorizonWarm.x, skyHorizonWarm.y, skyHorizonWarm.z);
        shader.setUniform3f("uSunColor", sunColor.x, sunColor.y, sunColor.z);

        shader.setUniform1f("uSunsetFactor", sunsetFactor);
        shader.setUniform1f("uNightFactor", nightFactor);
        shader.setUniform1f("uHazeDensity", hazeDensity);

        shader.setUniform3f("uCamPos", camX, camY, camZ);
        shader.setUniform3f("uSunLin", sunLin.x, sunLin.y, sunLin.z);
        shader.setUniform3f("uAmbientLin", ambientLin.x, ambientLin.y, ambientLin.z);

        shader.setUniform1f("uCloudAltLow", cloudAltLow);
        shader.setUniform1f("uCloudThick", cloudThick);
        shader.setUniform1f("uCloudCoverage", cloudCoverage);
        shader.setUniform1f("uCloudDensity", cloudDensity);
        shader.setUniform3f("uCloudWind", windOffsetX, 0.0f, windOffsetZ);
        shader.setUniform1i("uCloudGenus", cloudGenus);
        shader.setUniform1f("uTime", timeSec);

        // Hero VDB uniforms (density slider scales around verified 0.16 baseline)
        shader.setUniform3f("uCloudScaleMeters", heroScaleMeters.x, heroScaleMeters.y, heroScaleMeters.z);
        shader.setUniform1f("uCloudDensityMult", heroDensityBase * (cloudDensity / 0.055f));
        int effectiveLow = (cloudGenus == 12) ? lowGenus : cloudGenus;
        float activeCellSize = switch (effectiveLow) {
            case 1 -> 1050.0f; // Cumulus Congestus
            case 2 -> 1380.0f; // Cumulonimbus (620-680m wide anvils)
            case 4 -> 920.0f;  // Stratocumulus (620-720m wide rolling banks)
            default -> heroCellSize;
        };
        shader.setUniform1f("uCloudCellSize", activeCellSize);

        shader.setUniform1i("uLowGenus", lowGenus);
        shader.setUniform1f("uLowAlt", lowAlt);
        shader.setUniform1f("uLowCov", lowCov);
        shader.setUniform1i("uMidGenus", midGenus);
        shader.setUniform1f("uMidAlt", midAlt);
        shader.setUniform1f("uMidOpacity", midOp);
        shader.setUniform1i("uHighGenus", highGenus);
        shader.setUniform1f("uHighAlt", highAlt);
        shader.setUniform1f("uHighOpacity", highOp);
        shader.setUniform1f("uStormDarken", stormDarken);
    }
}
