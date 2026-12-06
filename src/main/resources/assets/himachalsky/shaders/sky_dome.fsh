#version 330 core

in vec3 vRayDir;
out vec4 fragColor;

uniform vec3 uSunDir;
uniform vec3 uSkyZenith;
uniform vec3 uSkyMid;
uniform vec3 uSkyHorizon;
uniform vec3 uSkyHorizonWarm;
uniform vec3 uSunColor;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform float uSpectrumMood;
uniform float uCloudSizeMult;
uniform float uCrepuscularRays;
uniform mat4 uPrevViewProjNoTrans;
uniform int uHasPrevCloud;
uniform int uCloudFrameIdx;
uniform vec3 uSunScreenUV;
uniform float uNightFactor;
uniform float uHazeDensity;

uniform vec3 uCamPos;
uniform vec3 uSunLin;
uniform vec3 uAmbientLin;
uniform float uCloudAltLow;
uniform float uCloudCoverage;
uniform vec3 uCloudWind;
uniform int uCloudGenus;
uniform float uTime;

uniform vec3 uCloudScaleMeters;
uniform float uCloudDensityMult;
uniform float uCloudCellSize;

uniform sampler2D uCloudWeatherMap;
uniform sampler2D uSceneDepthTex;
uniform sampler3D uCloudDetail3D;
uniform sampler3D uCumulusHero3D;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
uniform sampler3D uStormHero3D;
uniform sampler3D uOvercastHero3D;
uniform sampler2D uCloudBuffer2D;

uniform int uLowGenus;
uniform float uLowAlt;
uniform float uLowCov;
uniform int uMidGenus;
uniform float uMidAlt;
uniform float uMidOpacity;
uniform int uHighGenus;
uniform float uHighAlt;
uniform float uHighOpacity;
uniform float uStormDarken;
uniform float uFrontLead;
uniform float uFrontStrength;
uniform float uFrontThunder;
uniform int uMoonPhase;
uniform int uRenderPass;
uniform int uHasSceneDepth;
uniform vec3 uViewportSize;
uniform float uSupercellActive;
uniform vec3 uSupercellPos;
uniform int uSupercellVariant;
uniform float uRainMorph;

const float PLANET_R = 45000.0;
const float PI = 3.14159265;
const vec2 STORM_WIND_DIR = vec2(0.93473, 0.35536);

vec3 acesFilm(vec3 x) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}

float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4);
    return (1.0 - g2) / (denom * sqrt(denom));
}

float cumulusHG(float cosTheta, float g) {
    float g2 = g * g;
    float r = inversesqrt(max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4));
    return (1.0 - g2) * (r * r * r) * (0.25 / PI);
}

// Precompute 4-octave multi-scattering phase weights once per ray (eliminates 8 sqrt + 8 div per step)
vec4 precomputeCloudPhase4(float cosTheta) {
    const float a = 0.42;
    const float normW = 1.0 / (1.0 + a + a * a + a * a * a);
    float p0 = 0.75 * cumulusHG(cosTheta, 0.72)       + 0.25 * cumulusHG(cosTheta, -0.25);
    float p1 = 0.75 * cumulusHG(cosTheta, 0.36)       + 0.25 * cumulusHG(cosTheta, -0.125);
    float p2 = 0.75 * cumulusHG(cosTheta, 0.18)       + 0.25 * cumulusHG(cosTheta, -0.0625);
    float p3 = 0.75 * cumulusHG(cosTheta, 0.09)       + 0.25 * cumulusHG(cosTheta, -0.03125);
    return vec4(p0, p1 * a, p2 * (a * a), p3 * (a * a * a)) * normW;
}

float evalMultiScatterFast(float opticalDepth, vec4 phase4) {
    return dot(phase4, exp(-opticalDepth * vec4(1.0, 0.45, 0.2025, 0.091125)));
}

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

vec3 cumulusHash32(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yzz) * p3.zyx);
}

// Organic wavy rain-front field shared by fair clouds AND Nimbostratus (zero double-spawning)
float evalOrganicRainFront(vec2 worldXZ, vec2 camXZ) {
    float warp = (texture(uCloudWeatherMap, (worldXZ - uCloudWind.xz * 0.35) * 0.00014).a - 0.5) * 3200.0;
    float distBehind = (uFrontLead + warp) - dot(worldXZ - camXZ, STORM_WIND_DIR);
    float spatial = smoothstep(-900.0, 2400.0, distBehind) * uFrontStrength;
    return clamp(max(spatial, uRainMorph), 0.0, 1.0);
}

// ============================================================================
// ISOLATED 3D VDB HERO LAYER (0: Cumulus, 1: Congestus, 3: Stratocumulus)
// ============================================================================
// Casts the overhanging supercell anvil's shadow onto flanking low Cumulus clouds (fixes bright puffs under dark anvil)
float evalAnvilShadowOnPoint(vec3 worldP, vec3 sunDir) {
    if (uSupercellActive <= 0.01) return 0.0;
    const vec3 ANVIL_SCALES[4] = vec3[4](
        vec3(3500.0, 1500.0, 3900.0), vec3(3250.0, 1440.0, 4050.0),
        vec3(3650.0, 1580.0, 3750.0), vec3(3400.0, 1520.0, 3850.0)
    );
    const vec4 VAR_MASKS[4] = vec4[4](
        vec4(1.0, 0.0, 0.0, 0.0), vec4(0.0, 1.0, 0.0, 0.0),
        vec4(0.0, 0.0, 1.0, 0.0), vec4(0.0, 0.0, 0.0, 1.0)
    );
    int vIdx = uSupercellVariant & 3;
    vec3 sc = ANVIL_SCALES[vIdx] * clamp(uCloudSizeMult, 0.6, 1.8);
    vec3 bMin = vec3(uSupercellPos.x - sc.x * 0.5, uSupercellPos.y, uSupercellPos.z - sc.z * 0.5);
    vec3 bMax = vec3(uSupercellPos.x + sc.x * 0.5, uSupercellPos.y + sc.y, uSupercellPos.z + sc.z * 0.5);

    vec3 safeDir = vec3(
        abs(sunDir.x) > 1e-5 ? sunDir.x : 1e-5,
        max(sunDir.y, 0.08),
        abs(sunDir.z) > 1e-5 ? sunDir.z : 1e-5
    );
    vec3 invD = 1.0 / safeDir;
    vec3 t0 = (bMin - worldP) * invD;
    vec3 t1 = (bMax - worldP) * invD;
    float tEnter = max(max(min(t0.x, t1.x), max(min(t0.y, t1.y), min(t0.z, t1.z))), 0.0);
    float tExit  = min(min(max(t0.x, t1.x), min(max(t0.y, t1.y), max(t0.z, t1.z))), 14000.0);
    if (tExit <= tEnter) return 0.0;

    float seg = tExit - tEnter;
    float od = 0.0;
    for (int k = 0; k < 2; ++k) {
        vec3 sp = worldP + safeDir * (tEnter + seg * (k == 0 ? 0.30 : 0.68));
        vec3 lp = sp - uSupercellPos;
        vec3 uvw = vec3(lp.x / sc.x + 0.5, lp.y / sc.y, lp.z / sc.z + 0.5);
        if (all(greaterThanEqual(uvw, vec3(0.0))) && all(lessThanEqual(uvw, vec3(1.0)))) {
            od += dot(texture(uStormHero3D, uvw), VAR_MASKS[vIdx]) * 0.018 * seg;
        }
    }
    return od * uSupercellActive;
}
float cumulusSampleCell(
    vec3 localPos, vec3 worldP, vec3 invScale, mat2 rotXZ, vec2 mirrorXZ,
    vec3 warpOff, vec4 chanMask, float nearDetail, bool doDetail, out float outBillow
) {
    outBillow = 1.0;
    vec2 rXZ = (rotXZ * localPos.xz) * mirrorXZ;
    vec3 uvw = vec3(
        rXZ.x * invScale.x + 0.5,
        localPos.y * invScale.y,
        rXZ.y * invScale.z + 0.5
    );
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) {
        return 0.0;
    }
    float d = dot(texture(uCumulusHero3D, uvw), chanMask);
    if (doDetail && d > 0.004) {
        // Multi-scale hemispherical Worley domes carved right out to the silhouette (plump cotton balls!)
        vec3 curlOff = vec3(
            texture(uCloudWeatherMap, worldP.xz * 0.0028).g - 0.5,
            0.0,
            texture(uCloudWeatherMap, worldP.xz * 0.0028 + 0.37).b - 0.5
        ) * 10.0;
        float detMacro = texture(uCloudDetail3D, uvw * 3.1 + warpOff).r;
        float detFine  = (nearDetail > 0.03)
            ? texture(uCloudDetail3D, (worldP + curlOff - uCloudWind * 0.45) * 0.0145).r
            : detMacro;
        float billow = mix(detMacro, detMacro * 0.42 + detFine * 0.58, nearDetail);
        outBillow = billow;

        // Horizon/Nubis billow remap: turns soft voxel fringes into crisp rounded cauliflower domes
        float erode = mix(0.28, 0.54, nearDetail) * smoothstep(0.96, 0.04, d);
        float cut = (1.0 - billow) * erode;
        float remapped = clamp((d - cut) / max(1.0 - cut, 0.16), 0.0, 1.0);
        // Steeper condensation slope gives plump opaque cotton volume instead of wispy mist
        d = smoothstep(0.0, 0.68, remapped) * mix(0.84, 1.18, billow);
    }
    return d;
}

vec4 renderCumulusHeroLayer(
    vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin,
    int genus, float baseY, float coverage, float overcastDim, bool useRainHandoff,
    vec4 supercellCol, float supercellDist, out bool supercellInserted
) {
    supercellInserted = false;
    float maxLayerH = (genus == 1) ? (475.0 * 1.25)
                    : (genus == 3) ? (270.0 * 1.22)
                    : (uCloudScaleMeters.y * 1.34);
    float topY  = baseY + maxLayerH * clamp(uCloudSizeMult, 0.6, 1.8);

    if (ro.y < baseY && rd.y <= 0.003) return vec4(0.0, 0.0, 0.0, 1.0);
    if (ro.y > topY  && rd.y >= -0.003) return vec4(0.0, 0.0, 0.0, 1.0);

    float safeRy = abs(rd.y) > 1e-5 ? rd.y : (rd.y >= 0.0 ? 1e-5 : -1e-5);
    float tSlab0 = (baseY - ro.y) / safeRy;
    float tSlab1 = (topY  - ro.y) / safeRy;
    float tLayerEnter = max(min(tSlab0, tSlab1), 0.0);
    float maxFarDist  = (genus == 1) ? 11500.0 : (genus == 3 ? 11200.0 : 7200.0);
    float tLayerExit  = min(max(tSlab0, tSlab1), maxFarDist);
    if (tLayerExit <= tLayerEnter) return vec4(0.0, 0.0, 0.0, 1.0);

    float cellSize = max(uCloudCellSize, 400.0);
    vec2 startXZ = (ro.xz + rd.xz * tLayerEnter) - uCloudWind.xz;
    vec2 cell = floor(startXZ / cellSize);

    vec2 stepDir = vec2(rd.x >= 0.0 ? 1.0 : -1.0, rd.z >= 0.0 ? 1.0 : -1.0);
    bool hasX = abs(rd.x) > 1e-4;
    bool hasZ = abs(rd.z) > 1e-4;
    vec2 invRdXZ = vec2(hasX ? (1.0 / rd.x) : 0.0, hasZ ? (1.0 / rd.z) : 0.0);
    vec2 tDelta = vec2(hasX ? abs(cellSize * invRdXZ.x) : 1e20, hasZ ? abs(cellSize * invRdXZ.y) : 1e20);
    vec2 nextBound = (cell + max(stepDir, vec2(0.0))) * cellSize;
    vec2 tMax = vec2(
        hasX ? (tLayerEnter + (nextBound.x - startXZ.x) * invRdXZ.x) : 1e20,
        hasZ ? (tLayerEnter + (nextBound.y - startXZ.y) * invRdXZ.y) : 1e20
    );

    vec3 safeRd = vec3(
        abs(rd.x) > 1e-6 ? rd.x : 1e-6,
        abs(rd.y) > 1e-6 ? rd.y : 1e-6,
        abs(rd.z) > 1e-6 ? rd.z : 1e-6
    );
    vec3 invRd = 1.0 / safeRd;

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float stormDim = clamp(max(overcastDim, uRainMorph), 0.0, 1.0);
    float silverCoeff = 0.28 * pow(max(cosTheta, 0.0), 6.0) * (1.0 - stormDim);
    float twiDim = mix(1.0, 0.22, uTwilightDark);
    float sunVis = smoothstep(-0.14, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.94) * mix(1.0, 0.34, uTwilightDark * 0.85);

    vec3 moonDir = -sunDir;
    float cosMoon = dot(rd, moonDir);
    float moonVis = smoothstep(0.02, 0.25, moonDir.y) * uNightFactor;
    float moonRim = 0.20 + 0.80 * pow(max(cosMoon, 0.0), 4.0);
    vec3 moonRad = vec3(0.009, 0.013, 0.022) * moonVis * moonRim;
    vec3 nightAmb = vec3(0.0022, 0.0036, 0.0074) * uNightFactor;

    float stormMood = (genus == 3) ? 0.94 : 1.0;
    vec3 alpenglow = mix(mix(vec3(1.0), vec3(1.30, 0.85, 0.60), uSunsetFactor), vec3(1.22, 0.62, 0.92), uDuskFactor);
    alpenglow = mix(alpenglow, vec3(1.0), stormDim);
    vec3 sunColEff = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.75, 0.84, 1.0), stormDim);
    vec3 stormAmbTop = vec3(0.10, 0.12, 0.17) * (1.0 - uNightFactor * 0.90);
    vec3 stormAmbBot = vec3(0.04, 0.05, 0.075) * (1.0 - uNightFactor * 0.90);

    vec3 sunRadiance  = sunColEff * alpenglow * (1.58 * 4.0 * PI) * stormMood * sunVis * mix(1.0, 0.03, stormDim);
    vec3 baseZenith   = mix(uAmbientLin * 0.82, vec3(0.68, 0.80, 0.96), 0.22) * stormMood * twiDim * (1.0 - uNightFactor * 0.92);
    vec3 dayUnder     = mix(uAmbientLin * 0.34, horizonLin * 0.40, 0.32 + 0.32 * uSunsetFactor) * mix(1.0, 0.42, uTwilightDark);
    vec3 baseUnder    = dayUnder * (1.0 - uNightFactor * 0.93);
    vec3 skyZenithCol = mix(baseZenith, stormAmbTop, stormDim * 0.82) + nightAmb * 1.15;
    vec3 skyUnderCol  = mix(baseUnder,  stormAmbBot, stormDim * 0.82) + nightAmb * 0.42;

    const float sunFrac[4] = float[4](0.04, 0.13, 0.30, 0.60);

    const vec3 CUMULUS_SCALES[4] = vec3[4](
        vec3(290.0, 152.0, 420.0),
        vec3(220.0, 110.0, 310.0),
        vec3(365.0, 155.0, 460.0),
        vec3(250.0, 126.0, 340.0)
    );
    const float CUMULUS_DENS[4] = float[4](0.185, 0.185, 0.175, 0.185);

    const vec3 CONGESTUS_SCALES[4] = vec3[4](
        vec3(459.0, 418.0, 567.0),
        vec3(392.0, 459.0, 513.0),
        vec3(540.0, 392.0, 729.0),
        vec3(432.0, 473.0, 594.0)
    );
    const float CONGESTUS_DENS[4] = float[4](0.120, 0.120, 0.115, 0.125);

    const vec3 SC_SCALES[4] = vec3[4](
        vec3(1150.0, 244.0, 1010.0),
        vec3(1190.0, 210.0, 1045.0),
        vec3(1295.0, 226.0,  685.0),
        vec3(1115.0, 270.0, 1045.0)
    );
    const float SC_DENS[4] = float[4](0.112, 0.105, 0.108, 0.126);

    const vec4 VAR_MASKS[4] = vec4[4](
        vec4(1.0, 0.0, 0.0, 0.0),
        vec4(0.0, 1.0, 0.0, 0.0),
        vec4(0.0, 0.0, 1.0, 0.0),
        vec4(0.0, 0.0, 0.0, 1.0)
    );

    bool hasSupercell = (supercellDist < 1e8 && supercellCol.a < 0.999);
    vec3 totalScat = vec3(0.0);
    float totalT = 1.0;

    for (int iter = 0; iter < 15; ++iter) {
        if (totalT < 0.025) break;

        vec3 rnd = cumulusHash32(cell);
        float spawnCov = (genus == 3) ? clamp(coverage + 0.28, 0.65, 0.96)
                       : (genus == 1) ? clamp(coverage * 0.72, 0.18, 0.42)
                       : coverage;
        if (rnd.x <= spawnCov) {
            float jitterAmt = (genus == 3) ? 0.10 : 0.26;
            vec2 cellCenterXZ = (cell + 0.5) * cellSize + (rnd.yz - 0.5) * (cellSize * jitterAmt) + uCloudWind.xz;

            float cellRain = useRainHandoff ? evalOrganicRainFront(cellCenterXZ, ro.xz) : 0.0;
            float cellKeep = 1.0 - smoothstep(0.18, 0.78, cellRain);

            if (cellKeep > 0.02) {
                float angle = rnd.y * 6.28318530718;
                mat2 rotXZ = mat2(cos(angle), -sin(angle), sin(angle), cos(angle));

                vec3 rnd2 = cumulusHash32(cell + vec2(43.1, 79.7));
                vec2 mirrorXZ = vec2(rnd2.x > 0.5 ? 1.0 : -1.0, rnd2.y > 0.5 ? 1.0 : -1.0);
                vec3 warpOff = vec3(rnd.z, rnd2.x, rnd2.y) * 4.5;

                int varIdx = int(floor(fract(rnd2.x * 11.3 + rnd2.y * 23.7 + rnd.z * 7.1) * 4.0)) & 3;
                vec4 chanMask = VAR_MASKS[varIdx];
                float baseDens;
                vec3 baseScale;
                if (genus == 1) {
                    baseDens = CONGESTUS_DENS[varIdx]; baseScale = CONGESTUS_SCALES[varIdx];
                } else if (genus == 3) {
                    baseDens = SC_DENS[varIdx]; baseScale = SC_SCALES[varIdx];
                } else {
                    baseDens = CUMULUS_DENS[varIdx]; baseScale = CUMULUS_SCALES[varIdx];
                }
                float cSz = clamp(uCloudSizeMult, 0.6, 1.8);
                float cellDensMult = (uCloudDensityMult * (baseDens / 0.16) * cellKeep) / cSz;

                vec3 stretch = (genus == 3)
                    ? vec3(mix(0.95, 1.12, rnd.z), mix(0.90, 1.12, rnd2.z), mix(0.95, 1.12, rnd2.x))
                    : vec3(mix(0.84, 1.18, rnd.z), mix(0.86, 1.16, rnd2.z), mix(0.84, 1.18, rnd2.x));
                vec3 cloudScale = baseScale * stretch * cSz * (1.0 + cellRain * 0.25);
                vec3 invScale = 1.0 / cloudScale;
                float cellBaseY = baseY + (rnd2.z - 0.5) * (genus == 3 ? 12.0 : 22.0);

                vec3 bMin = vec3(cellCenterXZ.x - cloudScale.x * 0.5, cellBaseY, cellCenterXZ.y - cloudScale.z * 0.5);
                vec3 bMax = vec3(cellCenterXZ.x + cloudScale.x * 0.5, cellBaseY + cloudScale.y, cellCenterXZ.y + cloudScale.z * 0.5);

                vec3 t0v = (bMin - ro) * invRd;
                vec3 t1v = (bMax - ro) * invRd;
                float tStart = max(max(min(t0v.x, t1v.x), max(min(t0v.y, t1v.y), min(t0v.z, t1v.z))), tLayerEnter);
                float tEnd   = min(min(max(t0v.x, t1v.x), min(max(t0v.y, t1v.y), max(t0v.z, t1v.z))), tLayerExit);

                if (tEnd > tStart) {
                    if (hasSupercell && !supercellInserted && tStart > supercellDist) {
                        totalScat += totalT * supercellCol.rgb;
                        totalT *= supercellCol.a;
                        supercellInserted = true;
                        if (totalT < 0.025) break;
                    }

                    float segLen = tEnd - tStart;
                    float targetStep = mix(8.0, 18.0, clamp(tStart / 2400.0, 0.0, 1.0));
                    int maxSteps = int(clamp(ceil(segLen / targetStep), 24.0, 46.0));
                    float ds = segLen / float(maxSteps);
                    float nearDetail = 1.0 - smoothstep(280.0, 3200.0, tStart);
                    float microStep = mix(4.5, 11.5, clamp(tStart / 2600.0, 0.0, 1.0));
                    float anvilShadowOD = evalAnvilShadowOnPoint(vec3(cellCenterXZ.x, cellBaseY + cloudScale.y * 0.5, cellCenterXZ.y), sunDir);
                    float underAnvil = (uSupercellActive > 0.01) ? smoothstep(2300.0, 1100.0, length(cellCenterXZ - uSupercellPos.xz)) * uSupercellActive : 0.0;
                    float sunMax = max(cloudScale.x, max(cloudScale.y, cloudScale.z)) * 0.65;

                    vec3 cloudScat = vec3(0.0);
                    float cloudT = 1.0;
                    float t = tStart + jitter * ds;
                    int emptyCount = 2;

                    for (int i = 0; i < 50; ++i) {
                        if (t >= tEnd || cloudT < 0.02) break;
                        bool coarse = (emptyCount >= 2);
                        float stepLen = coarse ? (ds * 2.0) : ds;
                        float sampleT = min(t + 0.5 * stepLen, tEnd);
                        vec3 p = ro + rd * sampleT;
                        vec3 localP = p - vec3(cellCenterXZ.x, cellBaseY, cellCenterXZ.y);
                        float nearFade = smoothstep(0.0, 34.0, sampleT);
                        float billowVal;
                        float d = cumulusSampleCell(localP, p, invScale, rotXZ, mirrorXZ, warpOff, chanMask, nearDetail, !coarse, billowVal) * nearFade;

                        if (d <= 0.0012) {
                            emptyCount++;
                            t += stepLen;
                            continue;
                        }
                        if (coarse) {
                            emptyCount = 0;
                            continue;
                        }
                        emptyCount = 0;

                        float sigmaT = d * cellDensMult;
                        float od = 0.0;
                        float bDummy;

                        // 1-tap short-range detail sun sample: carves bright sunlit crests & cool shadows on EVERY cotton ball!
                        float lobeLit = 1.0;
                        if (nearDetail > 0.04) {
                            vec3 spMicro = p + sunDir * microStep;
                            float dMicro = cumulusSampleCell(localP + sunDir * microStep, spMicro, invScale, rotXZ, mirrorXZ, warpOff, chanMask, nearDetail, true, bDummy);
                            od += dMicro * cellDensMult * microStep * 1.45;
                            // Directional lobe derivative boosts sun-facing rounded tops & deepens shadow backs
                            lobeLit = clamp(1.0 + (d - dMicro) * 0.95 * nearDetail, 0.42, 1.48);
                        }

                        float prevD = 0.0;
                        for (int s = 0; s < 4; ++s) {
                            float sd = sunFrac[s] * sunMax;
                            float mid = 0.5 * (prevD + sd);
                            float w = sd - prevD;
                            prevD = sd;
                            vec3 sp = p + sunDir * mid;
                            od += cumulusSampleCell(localP + sunDir * mid, sp, invScale, rotXZ, mirrorXZ, warpOff, chanMask, 0.0, false, bDummy) * cellDensMult * w;
                        }

                        float totalOd = od * 1.15 + anvilShadowOD;
                        float ms = evalMultiScatterFast(totalOd, phase4);
                        float powder = 1.0 - 0.52 * exp(-d * 6.5) * smoothstep(-0.2, 0.6, -cosTheta);
                        float silverBoost = 1.0 + silverCoeff * exp(-totalOd * 0.80);
                        vec3 direct = sunRadiance * ms * powder * lobeLit * silverBoost + moonRad * exp(-totalOd * 0.45);
                        float hFrac = clamp(localP.y / cloudScale.y, 0.0, 1.0);
                        // Crevice AO driven directly by hemispherical Worley valleys (billowVal)
                        float creviceAO = mix(0.56, 1.08, billowVal) * mix(0.52, 1.0, sqrt(clamp(1.0 - d * 0.68, 0.0, 1.0)));
                        vec3 ambTop = mix(skyZenithCol, skyUnderCol * 0.85, underAnvil * 0.68);
                        vec3 ambient = mix(skyUnderCol, ambTop, pow(hFrac, 0.72)) * creviceAO * (0.34 + 0.66 * exp(-totalOd * 0.52));

                        vec3 lum = (direct + ambient) * sigmaT;
                        float stepT = exp(-sigmaT * ds);
                        cloudScat += cloudT * ((lum - lum * stepT) / max(sigmaT, 1e-5));
                        cloudT *= stepT;
                        t += ds;
                    }

                    float farFade = smoothstep(maxFarDist - 120.0, maxFarDist - 2400.0, tStart);
                    float cloudOpacity = (1.0 - cloudT) * farFade;
                    cloudT = 1.0 - cloudOpacity;
                    float aerialK = (genus == 3 ? 0.00014 : (genus == 1 ? 0.00016 : 0.00025));
                    float aerial = exp(-tStart * aerialK);
                    vec3 blendedCloud = mix(horizonLin * cloudOpacity, cloudScat * farFade, aerial);
                    totalScat += totalT * blendedCloud;
                    totalT *= cloudT;
                }
            }
        }

        float tNext;
        if (tMax.x < tMax.y) {
            tNext = tMax.x;
            tMax.x += tDelta.x;
            cell.x += stepDir.x;
        } else {
            tNext = tMax.y;
            tMax.y += tDelta.y;
            cell.y += stepDir.y;
        }
        if (tNext > tLayerExit) break;
    }

    return vec4(totalScat, totalT);
}
// ============================================================================
// SEAMLESS CURVED-SHELL OVERCAST VDB (4: Stratus, 5: Nimbostratus)
// ============================================================================
vec2 intersectOvercastShell(float camY, float rdy, float radius) {
    float r0 = PLANET_R + camY;
    float b = r0 * rdy;
    float c = r0 * r0 - radius * radius;
    float disc = b * b - c;
    if (disc < 0.0) return vec2(-1.0);
    float sq = sqrt(disc);
    return vec2(-b - sq, -b + sq);
}

float sampleOvercastVdb(vec3 p, vec3 ro, float yLow, float thick, bool isNimbo, bool useFront) {
    vec3 rel = vec3(p.x - ro.x, p.y + PLANET_R, p.z - ro.z);
    float alt = length(rel) - PLANET_R;
    float h = (alt - yLow) / max(thick, 1.0);
    if (h <= 0.0 || h >= 1.0) return 0.0;

    float frontMask = 1.0;
    if (useFront) {
        frontMask = evalOrganicRainFront(p.xz, ro.xz);
        if (frontMask <= 0.005) return 0.0;
    }

    float tile = isNimbo ? 1650.0 : 1350.0;
    vec2 uvXZ = (p.xz - uCloudWind.xz * 0.45) / tile;
    vec4 s = texture(uOvercastHero3D, vec3(uvXZ.x, h, uvXZ.y));
    float blend = 0.5 + 0.5 * sin(uvXZ.x * 1.7 + uvXZ.y * 1.3);
    float d = isNimbo ? mix(s.b, s.a, blend) : mix(s.r, s.g, blend);
    if (isNimbo && d > 0.02) {
        float det = texture(uCloudDetail3D, (p - uCloudWind * 0.45) * 0.0055).r;
        d = clamp(d * mix(0.68, 1.24, det), 0.0, 1.0);
    }
    return d * frontMask;
}

vec4 renderOvercastVdbLayer(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, bool isNimbo, float yLow, float deckCov, bool useFront) {
    float thick = isNimbo ? 320.0 : 120.0;
    float yHigh = yLow + thick;
    float rInner = PLANET_R + yLow;
    float rOuter = PLANET_R + yHigh;

    vec2 hitInner = intersectOvercastShell(ro.y, rd.y, rInner);
    vec2 hitOuter = intersectOvercastShell(ro.y, rd.y, rOuter);
    float maxSeg = 3400.0;

    float tNear, tFar;
    if (ro.y < yLow) {
        if (rd.y <= -0.02 || hitInner.y <= 0.0) return vec4(0.0, 0.0, 0.0, 1.0);
        tNear = hitInner.y;
        tFar  = min(hitOuter.y, tNear + maxSeg);
    } else if (ro.y <= yHigh) {
        tNear = 0.0;
        tFar  = (hitInner.x > 0.0) ? min(hitInner.x, maxSeg) : min(hitOuter.y, maxSeg);
    } else {
        if (hitOuter.x <= 0.0) return vec4(0.0, 0.0, 0.0, 1.0);
        tNear = hitOuter.x;
        tFar  = (hitInner.x > 0.0) ? hitInner.x : hitOuter.y;
        tFar  = min(tFar, tNear + maxSeg);
    }
    if (tFar <= tNear) return vec4(0.0, 0.0, 0.0, 1.0);

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float sunVis = smoothstep(-0.10, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.92);

    float baseDens = (isNimbo ? 0.095 : 0.048) * (uCloudDensityMult / 0.16) * clamp(deckCov, 0.08, 1.0);
    vec3 stormHoriz = isNimbo ? mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78) : horizonLin;
    vec3 nightAmb = vec3(0.0020, 0.0032, 0.0065) * uNightFactor;

    vec3 sunRad, skyTop, skyBot;
    if (isNimbo) {
        vec3 nimboSun = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.72, 0.82, 0.98), 0.92); sunRad = nimboSun * (0.06 * 4.0 * PI) * sunVis;
        skyTop = mix(uAmbientLin * 0.50, vec3(0.42, 0.48, 0.56), 0.25) * (1.0 - uNightFactor * 0.92) + nightAmb * 1.1;
        skyBot = mix(uAmbientLin * 0.14, stormHoriz * 0.36, 0.45) * (1.0 - uNightFactor * 0.92) + nightAmb * 0.45;
    } else {
        sunRad = uSunLin * (0.92 * 4.0 * PI) * sunVis;
        skyTop = mix(horizonLin * 0.96, vec3(0.76, 0.80, 0.86) * (1.0 - uNightFactor * 0.92), 0.35) + nightAmb * 1.1;
        skyBot = mix(horizonLin * 0.66, uAmbientLin * 0.56, 0.34) * (1.0 - uNightFactor * 0.90) + nightAmb * 0.65;
    }

    const float sunFrac[4] = float[4](0.08, 0.22, 0.45, 0.80);
    vec3 accum = vec3(0.0);
    float trans = 1.0;

    float t = tNear;
    for (int i = 0; i < 40; ++i) {
        if (t >= tFar || trans < 0.015) break;
        float ds = clamp(12.0 + (t - tNear) * 0.055, 12.0, 68.0);
        float stepLen = min(ds, tFar - t);
        float sampleT = t + jitter * stepLen;
        vec3 p = ro + rd * sampleT;
        float d = sampleOvercastVdb(p, ro, yLow, thick, isNimbo, useFront) * smoothstep(0.0, 28.0, sampleT);
        float sigmaT = d * baseDens;
        if (sigmaT > 1e-4) {
            float od = 0.0;
            float prevD = 0.0;
            for (int s = 0; s < 4; ++s) {
                float sd = sunFrac[s] * thick * 1.10;
                float mid = 0.5 * (prevD + sd);
                float w = sd - prevD;
                prevD = sd;
                od += sampleOvercastVdb(p + sunDir * mid, ro, yLow, thick, isNimbo, useFront) * baseDens * w;
            }

            float ms = evalMultiScatterFast(od * 1.05, phase4);
            vec3 direct = sunRad * ms;
            vec3 rel = vec3(p.x - ro.x, p.y + PLANET_R, p.z - ro.z);
            float hFrac = clamp((length(rel) - PLANET_R - yLow) / thick, 0.0, 1.0);
            vec3 ambient = mix(skyBot, skyTop, pow(hFrac, 0.75)) * (0.42 + 0.58 * exp(-od * 0.50));

            vec3 lum = (direct + ambient) * sigmaT;
            float stepT = exp(-sigmaT * stepLen);
            accum += trans * ((lum - lum * stepT) / max(sigmaT, 1e-5));
            trans *= stepT;
        }
        t += stepLen;
    }

    float aerial = exp(-tNear * (isNimbo ? 0.00020 : 0.00034));
    float mistHoriz = isNimbo ? smoothstep(-0.01, 0.06, rd.y) : smoothstep(0.0, 0.14, rd.y);
    float blendFac = aerial * mix(0.20, 1.0, mistHoriz);
    vec3 finalCol = mix(stormHoriz * (1.0 - trans), accum, blendFac);
    return vec4(finalCol, trans);
}

// ============================================================================
// SOLITARY MONUMENTAL SUPERCELL CUMULONIMBUS (Option A: 3.5-4.0 km x 1.5 km)
// ============================================================================
float supercellSample(vec3 localPos, vec3 worldP, vec3 invScale, vec4 chanMask, bool doDetail, out float outBillow) {
    outBillow = 1.0;
    vec3 uvw = vec3(
        localPos.x * invScale.x + 0.5,
        localPos.y * invScale.y,
        localPos.z * invScale.z + 0.5
    );
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) return 0.0;
    float d = dot(texture(uStormHero3D, uvw), chanMask);
    if (doDetail && d > 0.005) {
        vec3 curlS = vec3(
            texture(uCloudWeatherMap, worldP.xz * 0.0012).g - 0.5,
            0.0,
            texture(uCloudWeatherMap, worldP.xz * 0.0012 + 0.41).b - 0.5
        ) * 24.0;
        float det1 = texture(uCloudDetail3D, (worldP + curlS - uCloudWind * 0.4) * 0.0044).r;
        float det2 = texture(uCloudDetail3D, (worldP + curlS * 0.5 - uCloudWind * 0.6) * 0.0115).r;
        float billow = det1 * 0.56 + det2 * 0.44;
        outBillow = billow;
        float erode = 0.46 * smoothstep(0.96, 0.05, d);
        float cut = (1.0 - billow) * erode;
        float remapped = clamp((d - cut) / max(1.0 - cut, 0.16), 0.0, 1.0);
        d = smoothstep(0.0, 0.72, remapped) * mix(0.84, 1.18, billow);
    }
    return d;
}

vec4 evalSupercellRainShaft(vec3 ro, vec3 rd, vec3 center, vec3 horizLin, out float shaftDist) {
    shaftDist = 1e9;
    if (uSupercellActive <= 0.01 || ro.y > center.y + 40.0) return vec4(0.0, 0.0, 0.0, 1.0);
    vec2 toC = center.xz - ro.xz;
    float horizLen = length(rd.xz);
    if (horizLen < 1e-4) return vec4(0.0, 0.0, 0.0, 1.0);
    vec2 dirXZ = rd.xz / horizLen;
    float proj = dot(toC, dirXZ);
    if (proj <= 0.0 || proj > 18000.0) return vec4(0.0, 0.0, 0.0, 1.0);
    float perp = length(toC - dirXZ * proj);
    float shaftR = 680.0;
    if (perp >= shaftR) return vec4(0.0, 0.0, 0.0, 1.0);

    float tMid = proj / horizLen;
    float hitY = ro.y + rd.y * tMid;
    if (hitY > center.y + 30.0 || hitY < -40.0) return vec4(0.0, 0.0, 0.0, 1.0);

    float radial = smoothstep(shaftR, shaftR * 0.18, perp);
    float vert = smoothstep(center.y + 30.0, center.y - 45.0, hitY) * smoothstep(-20.0, 55.0, hitY);
    vec2 hitXZ = ro.xz + rd.xz * tMid;
    float streak = texture(uCloudWeatherMap, vec2((hitXZ.x + hitXZ.y) * 0.0020, hitY * 0.0004)).g;
    float alpha = radial * vert * mix(0.45, 1.0, streak) * 0.46 * uSupercellActive * exp(-tMid * 0.00009);
    if (alpha > 0.005) shaftDist = tMid;
    vec3 col = mix(vec3(0.06, 0.08, 0.12), horizLin * 0.42, 0.35) * (1.0 - uNightFactor * 0.88);
    return vec4(col * alpha, 1.0 - alpha);
}

vec4 renderSingleSupercell(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, float overcastDim, out float outHitDist) {
    outHitDist = 1e9;
    if (uSupercellActive <= 0.01) return vec4(0.0, 0.0, 0.0, 1.0);

    const vec3 ANVIL_SCALES[4] = vec3[4](
        vec3(3500.0, 1500.0, 3900.0),
        vec3(3250.0, 1440.0, 4050.0),
        vec3(3650.0, 1580.0, 3750.0),
        vec3(3400.0, 1520.0, 3850.0)
    );
    const vec4 VAR_MASKS[4] = vec4[4](
        vec4(1.0, 0.0, 0.0, 0.0),
        vec4(0.0, 1.0, 0.0, 0.0),
        vec4(0.0, 0.0, 1.0, 0.0),
        vec4(0.0, 0.0, 0.0, 1.0)
    );

    int vIdx = uSupercellVariant & 3;
    float scSz = clamp(uCloudSizeMult, 0.6, 1.8);
    vec3 cloudScale = ANVIL_SCALES[vIdx] * scSz;
    vec3 invScale = 1.0 / cloudScale;
    vec4 chanMask = VAR_MASKS[vIdx];

    vec3 bMin = vec3(uSupercellPos.x - cloudScale.x * 0.5, uSupercellPos.y, uSupercellPos.z - cloudScale.z * 0.5);
    vec3 bMax = vec3(uSupercellPos.x + cloudScale.x * 0.5, uSupercellPos.y + cloudScale.y, uSupercellPos.z + cloudScale.z * 0.5);

    vec3 safeRd = vec3(
        abs(rd.x) > 1e-6 ? rd.x : 1e-6,
        abs(rd.y) > 1e-6 ? rd.y : 1e-6,
        abs(rd.z) > 1e-6 ? rd.z : 1e-6
    );
    vec3 invRd = 1.0 / safeRd;
    vec3 t0v = (bMin - ro) * invRd;
    vec3 t1v = (bMax - ro) * invRd;
    float tStart = max(max(min(t0v.x, t1v.x), max(min(t0v.y, t1v.y), min(t0v.z, t1v.z))), 0.0);
    float tEnd   = min(min(max(t0v.x, t1v.x), min(max(t0v.y, t1v.y), max(t0v.z, t1v.z))), 24000.0);

    float shaftDist;
    vec4 shaft = evalSupercellRainShaft(ro, rd, uSupercellPos, horizonLin, shaftDist);
    if (tEnd <= tStart) {
        outHitDist = shaftDist;
        return shaft;
    }

    outHitDist = min(shaftDist, mix(tStart, tEnd, 0.35));

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float scStorm = clamp(max(overcastDim, uRainMorph), 0.0, 1.0);
    float silverCoeff = 0.25 * pow(max(cosTheta, 0.0), 6.0) * (1.0 - scStorm);
    float twiDim = mix(1.0, 0.24, uTwilightDark);
    float sunVis = smoothstep(-0.14, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.94) * mix(1.0, 0.34, uTwilightDark * 0.85);
    vec3 moonDir = -sunDir;
    float moonVis = smoothstep(0.02, 0.25, moonDir.y) * uNightFactor;
    vec3 moonRad = vec3(0.009, 0.013, 0.022) * moonVis * (0.25 + 0.75 * pow(max(dot(rd, moonDir), 0.0), 4.0));

    vec3 alpenglow = mix(mix(vec3(1.0), vec3(1.32, 0.84, 0.58), uSunsetFactor), vec3(1.22, 0.62, 0.92), uDuskFactor);
    alpenglow = mix(alpenglow, vec3(1.0), scStorm);
    vec3 scSunLin = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.74, 0.84, 1.0), scStorm);
    vec3 nightAmb = vec3(0.0022, 0.0036, 0.0074) * uNightFactor;
    vec3 sunRadiance  = scSunLin * alpenglow * (1.64 * 4.0 * PI) * sunVis * mix(1.0, 0.04, scStorm);
    vec3 scStormTop = vec3(0.11, 0.13, 0.18) * (1.0 - uNightFactor * 0.90);
    vec3 scStormBot = vec3(0.035, 0.045, 0.068) * (1.0 - uNightFactor * 0.90);
    vec3 baseScTop = mix(uAmbientLin * 0.88, vec3(0.72, 0.82, 0.97), 0.24) * twiDim * (1.0 - uNightFactor * 0.92);
    vec3 baseScBot = mix(uAmbientLin * 0.14, vec3(0.05, 0.07, 0.11), 0.55) * mix(1.0, 0.45, uTwilightDark) * (1.0 - uNightFactor * 0.92);
    vec3 skyZenithCol = mix(baseScTop, scStormTop, scStorm * 0.88) + nightAmb * 1.15;
    vec3 skyUnderCol  = mix(baseScBot, scStormBot, scStorm * 0.88) + nightAmb * 0.40;

    float segLen = tEnd - tStart;
    float ds = segLen / 48.0;
    float cellDens = (0.036 / scSz) * (uCloudDensityMult / 0.16) * uSupercellActive;
    float sunMax = max(cloudScale.x, cloudScale.z) * 0.56;
    const float sunFrac[5] = float[5](0.03, 0.09, 0.20, 0.38, 0.66);

    vec3 cloudScat = vec3(0.0);
    float cloudT = 1.0;
    float t = tStart + jitter * ds;
    int emptyCount = 2;

    for (int i = 0; i < 54; ++i) {
        if (t >= tEnd || cloudT < 0.015) break;
        bool coarse = (emptyCount >= 2);
        float stepLen = coarse ? (ds * 2.0) : ds;
        float sampleT = min(t + 0.5 * stepLen, tEnd);
        vec3 p = ro + rd * sampleT;
        vec3 localP = p - uSupercellPos;
        float billowVal;
        float d = supercellSample(localP, p, invScale, chanMask, !coarse, billowVal) * smoothstep(0.0, 40.0, sampleT);
        if (d <= 0.001) {
            emptyCount++;
            t += stepLen;
            continue;
        }
        if (coarse) {
            emptyCount = 0;
            continue;
        }
        emptyCount = 0;

        float sigmaT = d * cellDens;
        float od = 0.0;
        float bDummy;

        // 1-tap short-range boiling cauliflower derivative on the supercell anvil & updraft tower
        vec3 spMicro = p + sunDir * 22.0;
        float dMicro = supercellSample(localP + sunDir * 22.0, spMicro, invScale, chanMask, true, bDummy);
        od += dMicro * cellDens * 30.0;
        float lobeLit = clamp(1.0 + (d - dMicro) * 1.10, 0.40, 1.52);

        float prevD = 0.0;
        for (int s = 0; s < 5; ++s) {
            float sd = sunFrac[s] * sunMax;
            float mid = 0.5 * (prevD + sd);
            float w = sd - prevD;
            prevD = sd;
            vec3 sp = p + sunDir * mid;
            od += supercellSample(localP + sunDir * mid, sp, invScale, chanMask, false, bDummy) * cellDens * w;
        }

        float ms = evalMultiScatterFast(od * 1.22, phase4);
        float powder = 1.0 - 0.58 * exp(-d * 5.8) * smoothstep(-0.25, 0.65, -cosTheta);
        float silver = 1.0 + silverCoeff * exp(-od * 0.80);
        vec3 direct = sunRadiance * 0.88 * ms * powder * lobeLit * silver + moonRad * exp(-od * 0.45);
        float hFrac = clamp(localP.y / cloudScale.y, 0.0, 1.0);
        float creviceAO = mix(0.54, 1.08, billowVal) * mix(0.45, 1.0, sqrt(clamp(1.0 - d * 0.74, 0.0, 1.0)));
        vec3 ambient = mix(skyUnderCol, skyZenithCol, smoothstep(0.05, 0.58, hFrac))
                     * creviceAO * (0.24 + 0.76 * exp(-od * 0.58));

        vec3 lum = (direct + ambient) * sigmaT;
        float stepT = exp(-sigmaT * ds);
        cloudScat += cloudT * ((lum - lum * stepT) / max(sigmaT, 1e-5));
        cloudT *= stepT;
        t += ds;
    }

    float farFade = smoothstep(24000.0, 19000.0, tStart);
    float cloudOp = (1.0 - cloudT) * farFade;
    cloudT = 1.0 - cloudOp;
    float aerial = exp(-tStart * 0.000055);
    vec3 finalCloud = mix(horizonLin * cloudOp, cloudScat * farFade, aerial);

    return vec4(shaft.rgb + shaft.a * finalCloud, shaft.a * cloudT);
}
// ============================================================================
// BAKED 1024x1024 MID/HIGH 2D CLOUD MAPS (6: Ac, 7: As, 8: Cc, 9: Cs, 10: Ci)
// ============================================================================
vec2 sampleHighMidMap(vec2 xz, int genus) {
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 6) {
        vec2 uv = (xz + w * 0.55) / 2400.0;
        vec4 m = texture(uMidClouds2D, uv);
        float softBreak = texture(uCloudWeatherMap, uv * 1.8).g;
        float d = clamp(m.r * mix(0.80, 1.18, softBreak), 0.0, 1.0);
        return vec2(d, m.g);
    } else if (genus == 7) {
        vec4 m = texture(uMidClouds2D, (xz + w * 0.45) / 4800.0);
        return vec2(clamp(m.b * (0.82 + 0.36 * m.a), 0.0, 1.0), m.b);
    } else if (genus == 8) {
        float r = texture(uHighClouds2D, (xz + w * 0.85) / 4200.0).r;
        return vec2(r, r);
    } else if (genus == 9) {
        float g = texture(uHighClouds2D, (xz + w * 1.10) / 6200.0).g;
        return vec2(g, g);
    } else {
        vec2 uv = (xz + w * 1.35) / 6800.0;
        vec2 off = vec2(0.0042, -0.0030);
        vec4 h0 = texture(uHighClouds2D, uv);
        vec4 h1 = texture(uHighClouds2D, uv + off);
        vec4 h2 = texture(uHighClouds2D, uv - off);
        float primary = h0.b * 0.48 + (h1.b + h2.b) * 0.26;
        float wisps   = h0.a * 0.50 + (h1.a + h2.a) * 0.25;
        float macro   = smoothstep(0.18, 0.78, texture(uCloudWeatherMap, uv * 1.35 + vec2(0.21, 0.67)).a);
        float c = pow(clamp(primary + wisps * 0.52, 0.0, 1.0), 1.30) * mix(0.35, 1.0, macro);
        return vec2(c, primary);
    }
}

float intersectSkyShell(float camY, float rdy, float layerY) {
    if (camY >= layerY || rdy <= 0.01) return -1.0;
    float r0 = PLANET_R + camY;
    float r1 = PLANET_R + layerY;
    float b = r0 * rdy;
    float c = r0 * r0 - r1 * r1;
    float disc = b * b - c;
    return (disc > 0.0) ? (-b + sqrt(disc)) : -1.0;
}

vec4 evalHighCloudLayer(vec3 ro, vec3 rd, vec3 sunDir, float cosTheta, vec3 horizLin, int genus, float yLayer, float opacityMult, float overcastDim) {
    float baseOp = (genus == 6) ? 0.88 : (genus == 7 ? 0.78 : (genus == 8 ? 0.80 : (genus == 9 ? 0.50 : 0.72)));
    float t = intersectSkyShell(ro.y, rd.y, yLayer);
    if (t <= 0.0 || t > 22000.0) return vec4(0.0, 0.0, 0.0, 1.0);

    vec2 xz = ro.xz + rd.xz * t;
    vec2 dh = sampleHighMidMap(xz, genus);
    float d = dh.x;
    float hSun = sampleHighMidMap(xz + sunDir.xz * 55.0, genus).y;
    float bumpAmt = (genus >= 8) ? 0.65 : 3.4;
    float lit = clamp(0.70 + (dh.y - hSun) * bumpAmt, 0.22, 1.38);

    float stormDim = clamp(max(overcastDim, uRainMorph), 0.0, 1.0); float sunVis = smoothstep(-0.16, 0.03, sunDir.y) * (1.0 - uNightFactor * 0.90) * mix(1.0, 0.04, stormDim);
    float phase = 0.65 + 0.45 * hgPhase(cosTheta, 0.58);
    float mRim = 0.25 + 0.75 * pow(max(dot(rd, -sunDir), 0.0), 4.0);
    vec3 moonLit = vec3(0.006, 0.009, 0.016) * mRim * smoothstep(0.02, 0.25, -sunDir.y) * uNightFactor;
    vec3 hiTint = mix(mix(vec3(1.0), vec3(1.38, 0.80, 0.64), uSunsetFactor), vec3(1.42, 0.78, 1.14), uDuskFactor); hiTint = mix(hiTint, vec3(1.0), stormDim); vec3 hiSun = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))), stormDim); vec3 direct = hiSun * hiTint * lit * phase * 1.22 * sunVis + moonLit;
    vec3 baseAmb = mix(uAmbientLin * 0.70, vec3(0.85, 0.90, 0.98), 0.35) * mix(1.0, 0.24, uTwilightDark) * (1.0 - uNightFactor * 0.86);
    vec3 stormAmb = vec3(0.11, 0.13, 0.18) * (1.0 - uNightFactor * 0.88);
    vec3 amb = mix(baseAmb, stormAmb, stormDim * 0.82) + vec3(0.0018, 0.0030, 0.0062) * uNightFactor;
    vec3 col = direct + amb;

    // 22-degree ice-crystal solar halo for Cirrostratus (genus 9)
    if (genus == 9) {
        float ang = acos(clamp(cosTheta, -1.0, 1.0));
        float haloR = exp(-pow((ang - 0.376) / 0.024, 2.0));
        float haloG = exp(-pow((ang - 0.386) / 0.026, 2.0));
        float haloB = exp(-pow((ang - 0.398) / 0.030, 2.0));
        vec3 haloCol = vec3(haloR * 1.15, haloG * 1.05, haloB * 1.10) * uSunLin * 0.95 * sunVis;
        col += haloCol * smoothstep(0.05, 0.25, d);
    }

    float fade = smoothstep(0.025, 0.14, rd.y) * exp(-t * 0.000085);
    float nightAlpha = mix(1.0, 0.58, uNightFactor);
    float alpha = clamp(d * baseOp * opacityMult * nightAlpha * fade, 0.0, 0.92);
    vec3 finalCol = mix(horizLin, col, exp(-t * 0.000095));
    return vec4(finalCol * alpha, 1.0 - alpha);
}

// Subtle vertical rain/virga curtains beneath Nimbostratus
vec4 evalRainCurtains(vec3 ro, vec3 rd, float yLow, vec3 horizLin, bool useFront) {
    if (ro.y > yLow || rd.y > 0.48 || rd.y < -0.15) return vec4(0.0, 0.0, 0.0, 1.0);
    float maxT = useFront ? 6500.0 : 2200.0;
    float tMid = clamp((yLow - 60.0 - ro.y) / max(rd.y, 0.03), 140.0, maxT);
    vec2 xz = ro.xz + rd.xz * tMid;
    float frontMask = useFront ? evalOrganicRainFront(xz, ro.xz) : 1.0;
    if (frontMask <= 0.02) return vec4(0.0, 0.0, 0.0, 1.0);

    vec2 sampleXZ = xz - uCloudWind.xz * 0.35;
    float shaft = texture(uCloudWeatherMap, sampleXZ * vec2(0.0016, 0.00032)).g;
    float macro = texture(uCloudWeatherMap, sampleXZ * 0.00022).a;
    float mask = smoothstep(0.36, 0.80, shaft * macro * 1.65) * smoothstep(0.48, 0.04, rd.y) * smoothstep(-0.12, 0.02, rd.y) * frontMask;
    float alpha = mask * 0.46 * exp(-tMid * 0.00024);
    vec3 rainCol = mix(uAmbientLin * 0.24, horizLin * 0.34, 0.5) * (1.0 - uNightFactor * 0.86);
    return vec4(rainCol * alpha, 1.0 - alpha);
}

vec4 raymarchClouds(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, float overcastDim) {
    float cosTheta = dot(rd, sunDir);

    // Genus 11 (Realistic Weather Auto) & Genus 2 (Manual Solitary Supercell)
    if (uCloudGenus == 11 || uCloudGenus == 2) {
        bool rainActive = (uCloudGenus == 11) && (uFrontStrength > 0.01 || uRainMorph > 0.01);

        // Evaluate solitary supercell first (1 AABB test) so low clouds depth-sort cleanly in front/behind it
        float supercellDist;
        vec4 supercell = renderSingleSupercell(ro, rd, sunDir, horizonLin, overcastDim, supercellDist);

        bool supercellInserted = false;
        vec4 low = vec4(0.0, 0.0, 0.0, 1.0);
        if (uLowGenus == 0 || uLowGenus == 1 || uLowGenus == 3) {
            low = renderCumulusHeroLayer(
                ro, rd, sunDir, horizonLin,
                uLowGenus, uLowAlt, uLowCov, overcastDim, rainActive,
                supercell, supercellDist, supercellInserted
            );
        } else if (uLowGenus == 4 || uLowGenus == 5) {
            low = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uLowGenus == 5, uLowAlt, uLowCov, false);
        }

        vec3 col = low.rgb;
        float trans = low.a;
        if (!supercellInserted && supercell.a < 0.999) {
            col += trans * supercell.rgb;
            trans *= supercell.a;
        }

        if (rainActive && trans > 0.02) {
            vec3 stormH = mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78);
            vec4 curtains = evalRainCurtains(ro, rd, 168.0, stormH, true);
            vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, true, 162.0, 0.96, true);
            vec3 rCol = curtains.rgb + curtains.a * deck.rgb;
            float rT  = curtains.a * deck.a;
            col += trans * rCol;
            trans *= rT;
        }

        if (trans > 0.03 && uMidGenus >= 6 && uMidOpacity > 0.01) {
            vec4 mid = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uMidGenus, uMidAlt, uMidOpacity, overcastDim);
            col += trans * mid.rgb;
            trans *= mid.a;
        }
        if (trans > 0.03 && uHighGenus >= 8 && uHighOpacity > 0.01) {
            vec4 high = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uHighGenus, uHighAlt, uHighOpacity, overcastDim);
            col += trans * high.rgb;
            trans *= high.a;
        }
        return vec4(col, trans);
    }

    // Manual Isolated 3D VDB Packs: Cumulus (0), Congestus (1), Stratocumulus (3)
    if (uCloudGenus == 0 || uCloudGenus == 1 || uCloudGenus == 3) {
        bool dummy;
        return renderCumulusHeroLayer(
            ro, rd, sunDir, horizonLin,
            uCloudGenus, uCloudAltLow, uCloudCoverage, overcastDim, false,
            vec4(0.0, 0.0, 0.0, 1.0), 1e9, dummy
        );
    }

    // Manual Seamless Overcast VDB Pack: Stratus (4) & Nimbostratus (5)
    if (uCloudGenus == 4 || uCloudGenus == 5) {
        vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uCloudGenus == 5, uCloudAltLow, clamp(uCloudCoverage + 0.35, 0.25, 1.0), false);
        if (uCloudGenus == 5) {
            vec3 stormH = mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78);
            vec4 rain = evalRainCurtains(ro, rd, uCloudAltLow, stormH, false);
            return vec4(rain.rgb * 0.65 + deck.rgb * rain.a, deck.a * rain.a);
        }
        return deck;
    }

    // Manual 2D High/Mid Cloud Maps (6..10)
    if (uCloudGenus >= 6 && uCloudGenus <= 10) {
        float manualY = (uCloudGenus == 6) ? 700.0 : (uCloudGenus == 7 ? 640.0 : (uCloudGenus == 8 ? 1320.0 : (uCloudGenus == 9 ? 1220.0 : 1450.0)));
        return evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uCloudGenus, manualY, 1.0, overcastDim);
    }

    return vec4(0.0, 0.0, 0.0, 1.0);
}

// ============================================================================
// PROCEDURAL PHASED MOON (MARIA + CORONA) & 3D TWINKLING STARFIELD
// ============================================================================
vec3 starHash33(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.xxy + p.yxx) * p.zyx);
}

float moonNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = fract(sin(dot(i, vec2(127.1, 311.7))) * 43758.5453);
    float b = fract(sin(dot(i + vec2(1.0, 0.0), vec2(127.1, 311.7))) * 43758.5453);
    float c = fract(sin(dot(i + vec2(0.0, 1.0), vec2(127.1, 311.7))) * 43758.5453);
    float d = fract(sin(dot(i + vec2(1.0, 1.0), vec2(127.1, 311.7))) * 43758.5453);
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

vec3 evalMoonAndStars(vec3 rd, vec3 sun, float effDarken) {
    vec3 outCol = vec3(0.0);
    float clearVis = 1.0 - effDarken * 0.94;
    if (clearVis <= 0.01) return outCol;

    vec3 moonDir = -sun;
    float moonAbove = smoothstep(-0.08, 0.04, moonDir.y) * smoothstep(-0.01, 0.025, rd.y);
    float moonDot = dot(rd, moonDir);
    float moonVis = moonAbove * smoothstep(0.05, 0.65, uNightFactor + uSunsetFactor * 0.35) * clearVis;

    float corona = pow(max(moonDot, 0.0), 48.0) * 0.20 + pow(max(moonDot, 0.0), 220.0) * 0.36;
    outCol += vec3(0.42, 0.56, 0.82) * corona * moonVis;

    float moonRadius = 0.032;
    float cosR = cos(moonRadius);
    float starMask = 1.0;
    if (moonDot > cosR - 0.002 && moonVis > 0.001) {
        vec3 upRef = (abs(moonDir.y) < 0.95) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
        vec3 mRight = normalize(cross(upRef, moonDir));
        vec3 mUp    = cross(moonDir, mRight);
        vec2 mUV = vec2(dot(rd, mRight), dot(rd, mUp)) / moonRadius;
        float r2 = dot(mUV, mUV);
        float disc = smoothstep(1.02, 0.94, sqrt(r2));
        starMask = 1.0 - disc;
        if (r2 < 1.04) {
            float mz = sqrt(max(0.0, 1.0 - min(r2, 1.0)));
            vec3 mNorm = vec3(mUV, mz);

            float phaseAng = float(uMoonPhase) * (2.0 * PI / 8.0);
            vec3 mLight = normalize(vec3(sin(phaseAng), 0.14, cos(phaseAng)));
            float phaseLit = smoothstep(-0.07, 0.14, dot(mNorm, mLight));
            float limb = 0.72 + 0.28 * pow(mz, 0.45);

            float n1 = moonNoise(mUV * 3.6 + vec2(1.4, 2.7));
            float n2 = moonNoise(mUV * 8.2 + vec2(5.1, 0.9));
            float n3 = moonNoise(mUV * 17.5 + vec2(2.3, 6.4));
            float maria = smoothstep(0.32, 0.72, n1 * 0.58 + n2 * 0.28 + n3 * 0.14);
            vec3 albedo = mix(vec3(0.56, 0.60, 0.66), vec3(0.95, 0.96, 0.99), maria);
            vec3 moonSurf = albedo * limb * mix(0.08, 1.15, phaseLit);
            outCol += moonSurf * disc * moonVis;
        }
    }

    float starVis = smoothstep(0.22, 0.82, uNightFactor) * smoothstep(0.02, 0.26, rd.y) * starMask * clearVis;
    starVis *= (1.0 - pow(max(moonDot, 0.0), 18.0) * 0.65);
    if (starVis > 0.01) {
        vec3 p1 = rd * 240.0;
        vec3 id1 = floor(p1);
        vec3 f1 = fract(p1) - 0.5;
        vec3 r1 = starHash33(id1);
        float d1 = length(f1 - (r1 - 0.5) * 0.65);
        float b1 = smoothstep(0.11, 0.015, d1) * step(0.92, r1.x) * pow(fract(r1.y * 17.3), 1.8);
        float tw1 = 0.80 + 0.20 * sin(uTime * (1.8 + r1.z * 2.5) + r1.x * 62.8);
        vec3 sCol1 = mix(vec3(0.75, 0.85, 1.0), vec3(1.0, 0.92, 0.78), r1.z);

        vec3 p2 = rd * 420.0 + vec3(13.7);
        vec3 id2 = floor(p2);
        vec3 f2 = fract(p2) - 0.5;
        vec3 r2 = starHash33(id2);
        float d2 = length(f2 - (r2 - 0.5) * 0.60);
        float b2 = smoothstep(0.09, 0.015, d2) * step(0.945, r2.x) * 0.55;

        outCol += (sCol1 * b1 * tw1 + vec3(0.82, 0.88, 1.0) * b2) * starVis * 0.95;
    }

    return outCol;
}

void evalHorizonAndDarken(
    vec3 rd, vec3 sun, float elev, float sunHorizAlign,
    out vec3 horizDirCol, out float effDarken, out bool isStratus
) {
    float hazeAmp = clamp(uHazeDensity > 0.001 ? uHazeDensity : 0.55, 0.0, 1.0);
    float horizonBand = exp(-elev * mix(5.0, 2.4, uSunsetFactor));
    float warmGlow = pow(sunHorizAlign, mix(2.4, 1.25, uSunsetFactor)) * horizonBand;

    horizDirCol = mix(
        uSkyHorizon,
        uSkyHorizonWarm,
        clamp(warmGlow * (0.45 + 0.55 * uSunsetFactor) + uSunsetFactor * 0.24, 0.0, 1.0)
    );
    float dayHumid = (1.0 - uSunsetFactor) * (1.0 - uNightFactor) * hazeAmp;
    horizDirCol = mix(horizDirCol, vec3(0.84, 0.89, 0.94), dayHumid * 0.32 * exp(-elev * 7.5));

    isStratus = (uCloudGenus == 4) || (uCloudGenus == 11 && uLowGenus == 4 && uFrontStrength < 0.25 && uRainMorph < 0.20);
    if (isStratus) {
        vec3 mistSky = vec3(0.68, 0.73, 0.78) * (1.0 - uNightFactor * 0.88);
        horizDirCol = mix(horizDirCol, mistSky * 1.03, 0.68);
    }

    float dirAlong = dot(rd.xz, STORM_WIND_DIR);
    float skyFrontMask = max(
        smoothstep(-2800.0, 2800.0, uFrontLead - dirAlong * 5000.0) * uFrontStrength,
        uRainMorph
    );
    effDarken = clamp(max(max(uStormDarken, uRainMorph * 0.94), skyFrontMask * mix(0.88, 0.78, uFrontThunder)), 0.0, 1.0);
    if (effDarken > 0.01) {
        vec3 stormSky = vec3(0.22, 0.26, 0.33)
                      * (1.0 - uNightFactor * 0.88);
        horizDirCol = mix(horizDirCol, stormSky * 1.02, effDarken * 0.88);
    }
}

void main() {
    vec3 rd = normalize(vRayDir);
    vec3 sun = normalize(uSunDir);

    // Pass 0: Offscreen HDR cloud buffer — early-reject terrain-occluded pixels & skip full sky math
    if (uRenderPass == 0) {
        if (rd.y < -0.16 && uCamPos.y < 155.0) {
            fragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
        if (uHasSceneDepth != 0) {
            vec2 invRes = 1.0 / max(uViewportSize.xy, vec2(1.0));
            vec2 uv = gl_FragCoord.xy * invRes;
            vec2 pad = invRes * 1.35;
            float d0 = texture(uSceneDepthTex, clamp(uv + vec2(-pad.x, -pad.y), vec2(0.001), vec2(0.999))).r;
            float d1 = texture(uSceneDepthTex, clamp(uv + vec2( pad.x, -pad.y), vec2(0.001), vec2(0.999))).r;
            float d2 = texture(uSceneDepthTex, clamp(uv + vec2(-pad.x,  pad.y), vec2(0.001), vec2(0.999))).r;
            float d3 = texture(uSceneDepthTex, clamp(uv + vec2( pad.x,  pad.y), vec2(0.001), vec2(0.999))).r;
            if (max(max(d0, d1), max(d2, d3)) < 0.9999) {
                fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
            }
        }

        float elev0 = clamp(rd.y, 0.0, 1.0);
        vec2 rdH0 = normalize(rd.xz + vec2(1e-5));
        vec2 sunH0 = normalize(sun.xz + vec2(1e-5));
        float sunHorizAlign0 = max(dot(rdH0, sunH0), 0.0);
        vec3 horizDirCol0;
        float effDarken0;
        bool isStratus0;
        evalHorizonAndDarken(rd, sun, elev0, sunHorizAlign0, horizDirCol0, effDarken0, isStratus0);
        vec3 horizLin0 = pow(max(horizDirCol0, vec3(0.0)), vec3(2.2));
        vec4 currCloud = raymarchClouds(uCamPos, rd, sun, horizLin0, effDarken0);
        // Ping-pong rotational temporal reprojection (6x effective cloud quality at zero extra GPU cost!)
        if (uHasPrevCloud != 0) {
            vec4 prevClip = uPrevViewProjNoTrans * vec4(rd * 4000.0, 1.0);
            if (prevClip.w > 0.1) {
                vec2 prevUv = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
                if (all(greaterThan(prevUv, vec2(0.004))) && all(lessThan(prevUv, vec2(0.996)))) {
                    vec4 prevCloud = texture(uCloudBuffer2D, prevUv);
                    vec2 curUv = gl_FragCoord.xy / max(uViewportSize.xy, vec2(1.0));
                    float motionPx = length((prevUv - curUv) * uViewportSize.xy);
                    float diffA = abs(prevCloud.a - currCloud.a);
                    float diffC = length(prevCloud.rgb - currCloud.rgb);
                    // Tight history clamp + motion rejection keeps cotton-ball rims razor sharp while still smoothing jitter
                    float blend = clamp(0.42 + motionPx * 0.22 + diffA * 3.2 + diffC * 0.95, 0.42, 0.95);
                    currCloud = mix(prevCloud, currCloud, blend);
                }
            }
        }
        fragColor = currCloud;
        return;
    }

    // Pass 1 (Composite) / Pass 2 (Native): Full-res sky spectrum, sun, Moon, stars & ACES tonemap
    float elev = clamp(rd.y, 0.0, 1.0);
    vec2 rdH = normalize(rd.xz + vec2(1e-5));
    vec2 sunH = normalize(sun.xz + vec2(1e-5));
    float sunHorizAlign = max(dot(rdH, sunH), 0.0);
    float antiSunAlign  = max(dot(rdH, -sunH), 0.0);

    vec3 horizDirCol;
    float effDarken;
    bool isStratus;
    evalHorizonAndDarken(rd, sun, elev, sunHorizAlign, horizDirCol, effDarken, isStratus);

    vec3 skyCol = mix(horizDirCol, uSkyMid, smoothstep(0.0, 0.38, elev));
    skyCol = mix(skyCol, uSkyZenith, smoothstep(0.22, 0.86, elev));
    skyCol = mix(skyCol, mix(uSkyMid * 0.58, horizDirCol * 0.72, 0.5), smoothstep(0.0, -0.30, rd.y));

    float rainClear = 1.0 - effDarken * 0.94; if (uSunsetFactor > 0.01 && rainClear > 0.02) {
        float solarRibbon = pow(sunHorizAlign, 2.2) * exp(-abs(rd.y - 0.02) * 8.5);
        float magentaArch = pow(sunHorizAlign, 1.1) * exp(-pow((elev - 0.22) / 0.15, 2.0));
        float venusBelt   = pow(antiSunAlign, 1.6) * exp(-pow((elev - 0.10) / 0.09, 2.0));
        float earthShadow = pow(antiSunAlign, 1.4) * exp(-elev * 14.0);
        skyCol += vec3(0.95, 0.36, 0.08) * solarRibbon * uSunsetFactor * 0.44 * rainClear;
        skyCol += vec3(0.48, 0.16, 0.34) * magentaArch * uSunsetFactor * 0.24 * rainClear;
        skyCol += vec3(0.58, 0.26, 0.42) * venusBelt   * uSunsetFactor * 0.26 * rainClear;
        skyCol = mix(skyCol, vec3(0.14, 0.18, 0.34), earthShadow * uSunsetFactor * 0.40);
    }
    if (uDuskFactor > 0.01 && rainClear > 0.02) {
        float pinkBelt   = exp(-pow((elev - 0.10) / 0.16, 2.0));
        float violetDome = smoothstep(0.08, 0.60, elev);
        skyCol += vec3(0.68, 0.24, 0.46) * pinkBelt * (0.58 + 0.42 * sunHorizAlign) * uDuskFactor * 0.36 * rainClear;
        skyCol += vec3(0.18, 0.07, 0.28) * violetDome * uDuskFactor * 0.22 * rainClear;
    }

    float twilightBand = smoothstep(-0.22, -0.02, sun.y) * smoothstep(0.10, -0.02, sun.y);
    float horizMask = exp(-abs(rd.y) * 9.0);
    skyCol += vec3(0.52, 0.24, 0.16) * twilightBand * horizMask * 0.45 * rainClear * (1.0 - uDuskFactor * 0.65);

    if (isStratus) {
        vec3 mistSky = vec3(0.68, 0.73, 0.78) * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, mistSky, 0.65);
    }

    if (effDarken > 0.01) {
        vec3 stormSky = vec3(0.22, 0.26, 0.33)
                      * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, effDarken * 0.88);
    }

    float sunCos = dot(rd, sun);
    float sunDot = max(sunCos, 0.0);
    float sd2 = sunDot * sunDot;
    float sd4 = sd2 * sd2;
    float sd8 = sd4 * sd4;
    float sd9 = sd8 * sunDot;
    float sd16 = sd8 * sd8;
    float sd32 = sd16 * sd16;
    float sd64 = sd32 * sd32;

    float stratusSunDim = isStratus ? 0.35 : 1.0;
    float sunAbove = smoothstep(-0.10, 0.03, sun.y) * (1.0 - effDarken * 0.88) * stratusSunDim;
    float discVis = smoothstep(-0.022, 0.012, sun.y) * smoothstep(-0.008, 0.018, rd.y) * (1.0 - effDarken * 0.92) * (isStratus ? 0.20 : 1.0);
    float mieGlow = sd9 * (0.10 + 0.24 * uSunsetFactor) * sunAbove
                  + sd64 * (0.18 + 0.22 * uSunsetFactor) * sunAbove;
    float discCore = smoothstep(0.99968, 0.99988, sunDot) * discVis;
    float discHalo = smoothstep(0.99920, 0.99972, sunDot) * discVis;
    vec3 sunDiscCol = mix(uSunColor, vec3(1.0, 0.96, 0.86), discCore * 0.85) * (discHalo * 0.55 + discCore * 0.95);

    skyCol += (uSunColor * mieGlow + sunDiscCol) * (1.0 - uNightFactor * 0.94);
    skyCol += evalMoonAndStars(rd, sun, max(effDarken, isStratus ? 0.72 : 0.0));

    // Deepen upper sky smoothly right after Golden so Dusk & Blue Hour aren't midday-bright
    if (uTwilightDark > 0.01) {
        float upperMask = mix(0.28, 1.0, smoothstep(0.04, 0.52, elev));
        skyCol *= mix(1.0, 0.56, uTwilightDark * (1.0 - uNightFactor * 0.85) * upperMask);
    }
    vec3 skyLin = pow(max(skyCol, vec3(0.0)), vec3(2.2));
    vec4 clouds;
    if (uRenderPass == 1) {
        vec2 screenUV = clamp(gl_FragCoord.xy / max(uViewportSize.xy, vec2(1.0)), vec2(0.001), vec2(0.999));
        clouds = texture(uCloudBuffer2D, screenUV);
    } else {
        vec3 horizLin = pow(max(horizDirCol, vec3(0.0)), vec3(2.2));
        clouds = raymarchClouds(uCamPos, rd, sun, horizLin, effDarken);
    }

    vec3 hdrCol = skyLin * clouds.a + clouds.rgb;
    // Crisp Sky-Only Crepuscular Rays (radial cloud-gap sunbeams, ZERO terrain fog washout!)
    if (uRenderPass == 1 && uCrepuscularRays > 0.01 && uSunScreenUV.z > 0.01 && sunAbove > 0.01 && sunDot > 0.15) {
        vec2 curUv = clamp(gl_FragCoord.xy / max(uViewportSize.xy, vec2(1.0)), vec2(0.001), vec2(0.999));
        vec2 toSun = uSunScreenUV.xy - curUv;
        float rayAcc = 0.0;
        float decay = 1.0;
        float jitR = ignHash(gl_FragCoord.xy);
        for (int r = 1; r <= 7; ++r) {
            float frac = (float(r) - 0.35 + 0.35 * jitR) / 7.5;
            vec2 suv = clamp(curUv + toSun * frac * 0.62, vec2(0.002), vec2(0.998));
            float skyGap = texture(uCloudBuffer2D, suv).a;
            rayAcc += skyGap * decay;
            decay *= 0.80;
        }
        rayAcc *= (1.0 / 4.2);
        float cone = pow(sunDot, 3.5) * uSunScreenUV.z * sunAbove * smoothstep(-0.04, 0.08, rd.y);
        // Stronger contrast when shafts pass through broken clouds
        float shaftMod = mix(0.45, 1.35, 1.0 - clouds.a * 0.72);
        vec3 rayTint = mix(uSunLin, vec3(1.25, 0.72, 0.42), uSunsetFactor * 0.75);
        rayTint = mix(rayTint, vec3(1.15, 0.54, 0.78), uDuskFactor * 0.70);
        hdrCol += rayTint * rayAcc * cone * shaftMod * uCrepuscularRays * 0.42;
    }
    vec3 mapped = acesFilm(hdrCol * mix(0.94, 1.04, uNightFactor));
    fragColor = vec4(pow(max(mapped, vec3(0.0)), vec3(1.0 / 2.2)), 1.0);
}
