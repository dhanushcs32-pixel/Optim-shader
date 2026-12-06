package com.himachal.sky.render;

import org.joml.Vector3f;

/**
 * CPU-side precomputed atmospheric & volumetric cloud uniforms (1 unit = 1 block = 1 m).
 */
public class CloudUniforms {
    public final Vector3f sunDir = new Vector3f(0.55f, 0.62f, 0.56f).normalize();
    public final Vector3f skyZenith = new Vector3f(0.35f, 0.56f, 0.81f);
    public final Vector3f skyMid = new Vector3f(0.54f, 0.70f, 0.86f);
    public final Vector3f skyHorizon = new Vector3f(0.73f, 0.83f, 0.91f);
    public final Vector3f skyHorizonWarm = new Vector3f(0.76f, 0.85f, 0.92f);
    public final Vector3f sunColor = new Vector3f(1.0f, 0.96f, 0.87f);

    public float sunsetFactor = 0.0f;
    public float duskFactor = 0.0f;
    public float twilightDark = 0.0f;
    public float manualSpectrum = 0.0f;
    public float cloudSeedX = 0.0f;
    public float cloudSeedZ = 0.0f;
    public float cloudSeedHash = 0.0f;
    public float windDirX = 0.92f;
    public float windDirZ = 0.39f;
    public float spectrumMood = 0.54f;
    public float cloudSizeMult = 1.10f;
    public float crepuscularRays = 0.72f;
    public float nightFactor = 0.0f;
    public float hazeDensity = 0.55f;

    public float cloudAltLow = 192.0f;
    public float cloudCoverage = 0.52f;
    public float cloudDensity = 0.055f;
    public float cloudWindSpeed = 6.5f;
    public int cloudGenus = SkySpectrumController.GENUS_AUTO;

    public final Vector3f heroScaleMeters = new Vector3f(289.75f, 151.52f, 420.0f);
    public float heroDensityBase = 0.16f;
    public float heroCellSize = 820.0f;

    public int lowGenus = 0;
    public float lowAlt = 210.0f;
    public float lowCov = 0.44f;
    public int midGenus = 6;
    public float midAlt = 720.0f;
    public float midOp = 0.18f;
    public int highGenus = 10;
    public float highAlt = 1450.0f;
    public float highOp = 0.36f;
    public float stormDarken = 0.0f;

    public float frontLead = -14000.0f;
    public float frontStrength = 0.0f;
    public float frontThunder = 0.0f;
    public int moonPhase = 0;
    public float supercellActive = 0.0f;
    public final Vector3f supercellPos = new Vector3f(0.0f, 175.0f, 0.0f);
    public int supercellVariant = 0;
    public float rainMorph = 0.0f;
    public float mcVanillaNight = 0.0f;
    public float terrainWetness = 0.0f;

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
        shader.setUniform1f("uDuskFactor", duskFactor);
        shader.setUniform1f("uTwilightDark", twilightDark);
        shader.setUniform1f("uManualSpectrum", manualSpectrum);
        shader.setUniform3f("uCloudSeed", cloudSeedX, cloudSeedZ, cloudSeedHash);
        shader.setUniform1f("uSpectrumMood", spectrumMood);
        shader.setUniform1f("uCloudSizeMult", cloudSizeMult);
        shader.setUniform1f("uCrepuscularRays", crepuscularRays);
        shader.setUniform1f("uNightFactor", nightFactor);
        shader.setUniform1f("uHazeDensity", hazeDensity);

        shader.setUniform3f("uCamPos", camX, camY, camZ);
        shader.setUniform3f("uSunLin", sunLin.x, sunLin.y, sunLin.z);
        shader.setUniform3f("uAmbientLin", ambientLin.x, ambientLin.y, ambientLin.z);

        shader.setUniform1f("uCloudAltLow", cloudAltLow);
        shader.setUniform1f("uCloudCoverage", cloudCoverage);
        shader.setUniform3f("uCloudWind", windOffsetX, 0.0f, windOffsetZ);
        shader.setUniform1i("uCloudGenus", cloudGenus);
        shader.setUniform1f("uTime", timeSec);

        shader.setUniform3f("uCloudScaleMeters", heroScaleMeters.x, heroScaleMeters.y, heroScaleMeters.z);
        shader.setUniform1f("uCloudDensityMult", heroDensityBase * (cloudDensity / 0.055f));
        int effectiveLow = (cloudGenus == SkySpectrumController.GENUS_AUTO || cloudGenus == 2) ? lowGenus : cloudGenus;
        float activeCellSize = switch (effectiveLow) {
            case 1 -> 2350.0f; // Sparse dramatic Cumulus Congestus turrets
            case 3 -> 1180.0f; // Stratocumulus rolling banks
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
        shader.setUniform1f("uFrontLead", frontLead);
        shader.setUniform1f("uFrontStrength", frontStrength);
        shader.setUniform1f("uFrontThunder", frontThunder);
        shader.setUniform1i("uMoonPhase", moonPhase);
        shader.setUniform1f("uSupercellActive", supercellActive);
        shader.setUniform3f("uSupercellPos", supercellPos.x, supercellPos.y, supercellPos.z);
        shader.setUniform1i("uSupercellVariant", supercellVariant);
        shader.setUniform1f("uRainMorph", rainMorph);
    }
}
