package com.optim.shader.render;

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
    public float heroCellSize = 960.0f;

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
    public float stratusMist = 0.0f;
    public float lightningFlash = 0.0f;
    public float lightningBoltVis = 0.0f;
    public float lightningSeed = 0.0f;
    public final Vector3f lightningDir = new Vector3f(0.0f, 0.34f, -0.94f).normalize();

    private final Vector3f sunLin = new Vector3f();
    private final Vector3f ambientLin = new Vector3f();
    private final Vector3f hazeValleyLin = new Vector3f();
    private final Vector3f hazeMieLin = new Vector3f();
    private float windOffsetX = 0.0f;
    private float windOffsetZ = 0.0f;
    private float timeSec = 0.0f;
    private final float[] hazeParams0Buf = new float[4];
    private final float[] hazeParams1Buf = new float[4];

    public float getWindOffsetX() { return windOffsetX; }
    public float getWindOffsetZ() { return windOffsetZ; }
    public Vector3f getSunLin() { return sunLin; }

    public void resetForNonOverworld() {
        sunsetFactor = 0.0f;
        duskFactor = 0.0f;
        twilightDark = 0.0f;
        manualSpectrum = 0.0f;
        crepuscularRays = 0.0f;
        nightFactor = 0.0f;
        hazeDensity = 0.0f;
        stormDarken = 0.0f;
        rainMorph = 0.0f;
        mcVanillaNight = 0.0f;
        terrainWetness = 0.0f;
        stratusMist = 0.0f;
        lightningFlash = 0.0f;
        lightningBoltVis = 0.0f;
    }

    private static float clamp01(float v) { return Math.max(0.0f, Math.min(1.0f, v)); }
    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }
    private static float smoothstep(float e0, float e1, float x) {
        float t = clamp01((x - e0) / (e1 - e0));
        return t * t * (3.0f - 2.0f * t);
    }

    public void uploadHazeUniforms(SkyShaderProgram shader, float camY, float seaLevel, float effHaze) {
        float hazeAmp = clamp01(effHaze);
        float stormAmt = Math.max(stormDarken, rainMorph);
        float kFall = lerp(0.048f, 0.026f, stormAmt);
        float y0 = Math.max(camY - (seaLevel + 5.0f), -8.0f);
        float valleySigma = (0.0018f + 0.0014f * sunsetFactor + 0.0068f * stormAmt + 0.0012f * nightFactor) * (0.42f + 0.72f * hazeAmp);
        float valleyBase = valleySigma * (float) Math.exp(-kFall * y0);
        float valleyMax = lerp(0.46f, 0.76f, stormAmt);
        float sunVis = smoothstep(-0.08f, 0.14f, sunDir.y) * (1.0f - nightFactor * 0.96f) * (1.0f - smoothstep(0.08f, 0.72f, stormAmt)) * (1.0f - stratusMist * 0.82f);
        float mieExp = lerp(4.6f, 3.0f, sunsetFactor);
        float highCamAtten = (float) Math.exp(-Math.max(camY - 72.0f, 0.0f) * 0.016f);
        float mieSigma = lerp(0.0024f, 0.0034f, sunsetFactor) * (0.42f + 0.65f * hazeAmp) * (0.45f + 0.55f * highCamAtten);
        float mieMax = lerp(0.28f, 0.36f, sunsetFactor);

        hazeParams0Buf[0] = kFall;   hazeParams0Buf[1] = valleyBase; hazeParams0Buf[2] = valleyMax; hazeParams0Buf[3] = hazeAmp;
        hazeParams1Buf[0] = mieExp;  hazeParams1Buf[1] = mieSigma;   hazeParams1Buf[2] = sunVis;    hazeParams1Buf[3] = mieMax;
        shader.setUniform3f("uHazeValleyLin", hazeValleyLin.x, hazeValleyLin.y, hazeValleyLin.z);
        shader.setUniform3f("uHazeMieLin", hazeMieLin.x, hazeMieLin.y, hazeMieLin.z);
        shader.setUniform4fv("uHazeParams0", hazeParams0Buf);
        shader.setUniform4fv("uHazeParams1", hazeParams1Buf);
    }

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

        float stormAmt = Math.max(stormDarken, rainMorph);
        float warmLift = Math.max(sunsetFactor, duskFactor * 0.85f) * (1.0f - nightFactor * 0.85f) * (1.0f - stormAmt * 0.70f);
        float ambR = skyZenith.x * 0.56f + skyMid.x * 0.30f + skyHorizon.x * 0.14f;
        float ambG = skyZenith.y * 0.56f + skyMid.y * 0.30f + skyHorizon.y * 0.14f;
        float ambB = skyZenith.z * 0.56f + skyMid.z * 0.30f + skyHorizon.z * 0.14f;
        ambR = lerp(ambR, skyHorizonWarm.x * 0.58f + skyMid.x * 0.42f, warmLift * 0.55f);
        ambG = lerp(ambG, skyHorizonWarm.y * 0.52f + skyMid.y * 0.48f, warmLift * 0.50f);
        ambB = lerp(ambB, skyHorizonWarm.z * 0.48f + skyMid.z * 0.52f, warmLift * 0.46f);
        if (lightningFlash > 0.005f) {
            ambR = clamp01(ambR + lightningFlash * 0.38f);
            ambG = clamp01(ambG + lightningFlash * 0.44f);
            ambB = clamp01(ambB + lightningFlash * 0.58f);
        }
        ambientLin.set(toLinear(ambR), toLinear(ambG), toLinear(ambB));
        float hx = toLinear(skyHorizon.x), hy = toLinear(skyHorizon.y), hz = toLinear(skyHorizon.z);
        float wx = toLinear(skyHorizonWarm.x), wy = toLinear(skyHorizonWarm.y), wz = toLinear(skyHorizonWarm.z);

        float vr = lerp(hx * 0.86f, wx * 0.94f, sunsetFactor * 0.65f);
        float vg = lerp(hy * 0.93f, wy * 0.94f, sunsetFactor * 0.65f);
        float vb = lerp(hz * 1.04f, wz * 0.94f, sunsetFactor * 0.65f);
        vr = lerp(vr, 0.28f, duskFactor * 0.65f);
        vg = lerp(vg, 0.15f, duskFactor * 0.65f);
        vb = lerp(vb, 0.30f, duskFactor * 0.65f);
        float sNight = 1.0f - nightFactor * 0.88f;
        float sNightLin = sNight * sNight;
        float sWarm = Math.max(sunsetFactor, duskFactor) * (1.0f - nightFactor * 0.90f);
        float sLerp = smoothstep(0.0f, 0.74f, stormAmt);
        vr = lerp(vr, (0.044f + 0.022f * sWarm) * sNightLin, sLerp);
        vg = lerp(vg, (0.065f + 0.004f * sWarm) * sNightLin, sLerp);
        vb = lerp(vb, (0.114f + 0.010f * duskFactor * (1.0f - nightFactor * 0.90f)) * sNightLin, sLerp);
        if (stratusMist > 0.01f) {
            float mW = stratusMist * 0.70f * (1.0f - sLerp);
            vr = lerp(vr, 0.36f * sNightLin, mW);
            vg = lerp(vg, 0.42f * sNightLin, mW);
            vb = lerp(vb, 0.50f * sNightLin, mW);
        }
        float twMul = lerp(1.0f, 0.52f, twilightDark * (1.0f - nightFactor * 0.70f));
        hazeValleyLin.set(
            lerp(vr * twMul, 0.012f, nightFactor * 0.92f),
            lerp(vg * twMul, 0.020f, nightFactor * 0.92f),
            lerp(vb * twMul, 0.040f, nightFactor * 0.92f)
        );

        float mr = lerp(lerp(wx, sunLin.x, 0.40f), 0.76f, sunsetFactor * 0.62f);
        float mg = lerp(lerp(wy, sunLin.y, 0.40f), 0.40f, sunsetFactor * 0.62f);
        float mb = lerp(lerp(wz, sunLin.z, 0.40f), 0.19f, sunsetFactor * 0.62f);
        float dmR = lerp(mr, 0.82f, duskFactor * 0.55f);
        float dmG = lerp(mg, 0.34f, duskFactor * 0.55f);
        float dmB = lerp(mb, 0.56f, duskFactor * 0.55f);
        float stormMieKill = Math.max(smoothstep(0.08f, 0.76f, stormAmt), stratusMist * 0.86f);
        hazeMieLin.set(
            lerp(dmR, hazeValleyLin.x, stormMieKill),
            lerp(dmG, hazeValleyLin.y, stormMieKill),
            lerp(dmB, hazeValleyLin.z, stormMieKill)
        );

        windOffsetX = elapsedSeconds * cloudWindSpeed * windDirX;
        windOffsetZ = elapsedSeconds * cloudWindSpeed * windDirZ;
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
        float cSz = Math.max(0.6f, Math.min(1.8f, cloudSizeMult));
        int effectiveLow = (cloudGenus == SkySpectrumController.GENUS_AUTO || cloudGenus == 2) ? lowGenus : cloudGenus;
        float activeCellSize = switch (effectiveLow) {
            case 1 -> 2350.0f * cSz; // Sparse dramatic Cumulus Congestus turrets
            case 3 -> 1620.0f * cSz; // Stratocumulus rolling banks (fits rotated OBB strictly inside cell)
            default -> heroCellSize * cSz;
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
