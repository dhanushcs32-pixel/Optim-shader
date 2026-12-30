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
uniform vec3 uCloudSeed;
uniform float uCloudSizeMult;
uniform mat4 uPrevViewProjNoTrans;
uniform mat4 uInvProj;
uniform float uMinCloudY;
uniform float uTerrainWetness;
uniform int uHasPrevCloud;
uniform int uCloudFrameIdx;
uniform float uNightFactor;
uniform float uHazeDensity;

uniform vec3 uCamPos;
uniform vec3 uSunLin;
uniform vec3 uAmbientLin;
uniform float uCloudAltLow;
uniform float uCloudCoverage;
uniform vec3 uCloudWind;
uniform vec2 uWindDir;
uniform int uCloudGenus;
uniform float uTime;


uniform float uCloudDensityMult;
uniform vec3 uCloudScaleMeters;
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
uniform sampler3D uCumulusSdf3D;
uniform sampler3D uStormSdf3D;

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

#include "common/math.glsl"
#include "common/cloud_grid.glsl"

const float PLANET_R = 45000.0;
const float INV_SDF_DIM = 1.0 / 32.0;

float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float r = inversesqrt(max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4));
    return (1.0 - g2) * (r * r * r);
}

float cumulusHG(float cosTheta, float g) {
    float g2 = g * g;
    float r = inversesqrt(max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4));
    return (1.0 - g2) * (r * r * r) * (0.25 / PI);
}

// Precompute 4-octave multi-scattering phase weights once per ray (exact, zero sqrt/div inside loop)
vec4 precomputeCloudPhase4(float cosTheta) {
    const float a = 0.47;
    const float normW = 1.0 / (1.0 + a + a * a + a * a * a);
    float p0 = 0.75 * cumulusHG(cosTheta, 0.72)  + 0.25 * cumulusHG(cosTheta, -0.25);
    float p1 = 0.75 * cumulusHG(cosTheta, 0.36)  + 0.25 * cumulusHG(cosTheta, -0.125);
    float p2 = 0.75 * cumulusHG(cosTheta, 0.18)  + 0.25 * cumulusHG(cosTheta, -0.0625);
    float p3 = 0.75 * cumulusHG(cosTheta, 0.09)  + 0.25 * cumulusHG(cosTheta, -0.03125);
    return vec4(p0, p1 * a, p2 * (a * a), p3 * (a * a * a)) * normW;
}



// ============================================================================
// ISOLATED 3D VDB HERO LAYER (0: Cumulus, 1: Congestus, 3: Stratocumulus)
// ============================================================================
float evalAnvilShadowOnPoint(vec3 worldP, vec3 sunDir, out float outCanopy) {
    outCanopy = 0.0;
    if (uSupercellActive <= 0.01) return 0.0;

    int vIdx = uSupercellVariant & 3;
    vec3 sc = ANVIL_SCALES[vIdx] * clamp(uCloudSizeMult, 0.6, 1.8);

    vec2 relXZ = worldP.xz - uSupercellPos.xz;
    float maxR = max(sc.x, sc.z) * 1.45;
    if (dot(relXZ, relXZ) > maxR * maxR) return 0.0;

    vec2 canUV = relXZ / sc.xz + 0.5;
    if (all(greaterThan(canUV, vec2(0.0))) && all(lessThan(canUV, vec2(1.0))) && worldP.y < uSupercellPos.y + sc.y * 0.85) {
        float c1 = dot(textureLod(uStormHero3D, vec3(canUV.x, 0.48, canUV.y), 0.0), VAR_MASKS[vIdx]);
        float c2 = dot(textureLod(uStormHero3D, vec3(canUV.x, 0.72, canUV.y), 0.0), VAR_MASKS[vIdx]);
        outCanopy = clamp((c1 + c2) * 1.65, 0.0, 1.0) * uSupercellActive;
    }

    vec3 bMin = vec3(uSupercellPos.x - sc.x * 0.5, uSupercellPos.y, uSupercellPos.z - sc.z * 0.5);
    vec3 bMax = vec3(uSupercellPos.x + sc.x * 0.5, uSupercellPos.y + sc.y, uSupercellPos.z + sc.z * 0.5);
    vec3 safeDir = vec3(
        abs(sunDir.x) > 1e-5 ? sunDir.x : (sunDir.x >= 0.0 ? 1e-5 : -1e-5),
        max(sunDir.y, 0.08),
        abs(sunDir.z) > 1e-5 ? sunDir.z : (sunDir.z >= 0.0 ? 1e-5 : -1e-5)
    );
    vec3 invD = 1.0 / safeDir;
    vec3 t0 = (bMin - worldP) * invD;
    vec3 t1 = (bMax - worldP) * invD;
    float tEnter = max(max(min(t0.x, t1.x), max(min(t0.y, t1.y), min(t0.z, t1.z))), 0.0);
    float tExit  = min(min(max(t0.x, t1.x), min(max(t0.y, t1.y), max(t0.z, t1.z))), 14000.0);
    if (tExit <= tEnter) return outCanopy * 1.8;

    float seg = tExit - tEnter;
    float od = 0.0;
    for (int k = 0; k < 2; ++k) {
        vec3 sp = worldP + safeDir * (tEnter + seg * (k == 0 ? 0.30 : 0.68));
        vec3 lp = sp - uSupercellPos;
        vec3 uvw = vec3(lp.x / sc.x + 0.5, lp.y / sc.y, lp.z / sc.z + 0.5);
        if (all(greaterThanEqual(uvw, vec3(0.0))) && all(lessThanEqual(uvw, vec3(1.0)))) {
            od += dot(textureLod(uStormHero3D, uvw, 0.0), VAR_MASKS[vIdx]) * 0.032 * seg;
        }
    }
    return max(od * uSupercellActive, outCanopy * 1.8);
}

// Linear part of the affine world -> UVW texture transform (evaluated once per cell instead of ~336x!)
vec3 toUvwDelta(vec3 v, mat2 rotXZ, vec2 mirrorXZ, vec3 invScale) {
    vec2 rXZ = (rotXZ * v.xz) * mirrorXZ;
    return vec3(rXZ.x * invScale.x, v.y * invScale.y, rXZ.y * invScale.z);
}

float sampleHeroRaw(vec3 uvw, vec4 chanMask) {
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) return 0.0;
    return dot(textureLod(uCumulusHero3D, uvw, 0.0), chanMask);
}

float sampleStormRaw(vec3 uvw, vec4 chanMask) {
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) return 0.0;
    return dot(textureLod(uStormHero3D, uvw, 0.0), chanMask);
}

// Exact bit-for-bit detail erosion operating directly on pre-transformed UVW coordinates
float cumulusSampleUvw(
    vec3 uvw, vec3 worldP, vec3 warpOff, vec4 chanMask,
    int genus, float nearDetail, out float outBillow
) {
    outBillow = 1.0;
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) {
        return 0.0;
    }
    float d = dot(textureLod(uCumulusHero3D, uvw, 0.0), chanMask);
    if (d > 0.002) {
        float hFrac = clamp(uvw.y, 0.0, 1.0);
        if (genus == 3) {
            vec4 wv = textureLod(uCloudWeatherMap, worldP.xz * 0.0028, 0.0);
            vec3 curlOff = vec3(wv.g - 0.5, 0.0, wv.b - 0.5) * 10.0;
            float detMacro = textureLod(uCloudDetail3D, uvw * 3.1 + warpOff, 0.0).r;
            float detFine  = (nearDetail > 0.08)
                ? textureLod(uCloudDetail3D, (worldP + curlOff - uCloudWind * 0.45) * 0.0052, 0.0).r
                : detMacro;
            float billow = mix(detMacro, detMacro * 0.82 + detFine * 0.18, nearDetail);
            outBillow = billow;
            float erode = mix(0.26, 0.48, nearDetail) * (1.0 - smoothstep(0.04, 0.96, d));
            float cut = (1.0 - billow) * erode;
            float remapped = clamp((d - cut) / max(1.0 - cut, 0.16), 0.0, 1.0);
            d = smoothstep(0.0, 0.68, remapped) * mix(0.86, 1.15, billow);
        } else if (genus == 1) {
            float detMacro = textureLod(uCloudDetail3D, uvw * 1.25 + warpOff, 0.0).r;
            float detMid   = (nearDetail > 0.08)
                ? textureLod(uCloudDetail3D, (worldP - uCloudWind * 0.45) * 0.0036, 0.0).r
                : detMacro;
            float billow = mix(detMacro, detMacro * 0.84 + detMid * 0.16, nearDetail);
            outBillow = billow;
            float baseSoft = smoothstep(0.12, 0.42, hFrac);
            float hTight = mix(0.18, 0.34, baseSoft);
            float erode = mix(0.18, hTight, nearDetail) * (1.0 - smoothstep(0.04, 0.96, d));
            float cut = (1.0 - billow) * erode;
            float remapped = clamp((d - cut) / max(1.0 - cut, 0.16), 0.0, 1.0);
            d = smoothstep(0.01, mix(0.70, 0.58, baseSoft), remapped) * mix(0.88, 1.14, billow);
        } else {
            float detMacro = textureLod(uCloudDetail3D, uvw * 1.75 + warpOff, 0.0).r;
            float detMid   = (nearDetail > 0.08)
                ? textureLod(uCloudDetail3D, (worldP - uCloudWind * 0.45) * 0.0050, 0.0).r
                : detMacro;
            float billow = mix(detMacro, detMacro * 0.80 + detMid * 0.20, nearDetail);
            outBillow = billow;
            float domeShape = mix(billow, billow * billow, 0.72);
            float baseSoft = smoothstep(0.14, 0.48, hFrac);
            float hTight = mix(0.20, 0.56, baseSoft);
            float erode = mix(0.24, hTight, nearDetail) * (1.0 - smoothstep(0.03, 0.96, d));
            float cut = (1.0 - domeShape) * erode;
            float remapped = clamp((d - cut) / max(1.0 - cut, 0.15), 0.0, 1.0);
            d = smoothstep(mix(0.01, 0.025, baseSoft), mix(0.70, 0.56, baseSoft), remapped) * mix(0.88, 1.14, billow);
        }
    }
    return d;
}

vec4 renderCumulusHeroLayer(
    vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin,
    int genus, float baseY, float coverage, float overcastDim, bool useRainHandoff,
    vec4 supercellCol, float supercellDist, out bool supercellInserted, float tSceneCap
) {
    supercellInserted = false;
    float cSz = clamp(uCloudSizeMult, 0.6, 1.8);
    float maxLayerH = (genus == 1) ? (475.0 * 1.25)
                    : (genus == 3) ? (270.0 * 1.22)
                    : (uCloudScaleMeters.y * 1.34);
    float slabMinY = baseY - ((genus == 3) ? 7.0 : 12.0);
    float topY     = baseY + maxLayerH * cSz;

    if (ro.y < slabMinY && rd.y <= 0.003) return vec4(0.0, 0.0, 0.0, 1.0);
    if (ro.y > topY     && rd.y >= -0.003) return vec4(0.0, 0.0, 0.0, 1.0);

    float safeRy = abs(rd.y) > 1e-5 ? rd.y : (rd.y >= 0.0 ? 1e-5 : -1e-5);
    float tSlab0 = (slabMinY - ro.y) / safeRy;
    float tSlab1 = (topY  - ro.y) / safeRy;
    float tLayerEnter = max(min(tSlab0, tSlab1), 0.0);
    float maxFarDist  = (genus == 1) ? 11500.0 : (genus == 3 ? 11200.0 : 7200.0);
    float tLayerExit  = min(min(max(tSlab0, tSlab1), maxFarDist), tSceneCap);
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

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float stormDim = clamp(max(overcastDim, uRainMorph), 0.0, 1.0);
    float silverBase = (genus == 3) ? 0.22 : (0.24 + 0.22 * uSunsetFactor);
    float ctP = max(cosTheta, 0.0);
    float ct2 = ctP * ctP;
    float silverCoeff = silverBase * (ct2 * ct2 * ctP) * (1.0 - stormDim);
    float powderAngle = 0.50 * smoothstep(-0.30, 0.58, -cosTheta);
    float twiDim = mix(1.0, 0.22, uTwilightDark);
    float sunVis = smoothstep(-0.17, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.94) * mix(1.0, 0.34, uTwilightDark * 0.85);

    vec3 moonDir = -sunDir;
    float cosMoon = dot(rd, moonDir);
    float moonVis = smoothstep(0.02, 0.25, moonDir.y) * uNightFactor;
    float cmP = max(cosMoon, 0.0);
    float cm2 = cmP * cmP;
    float moonRim = 0.20 + 0.80 * (cm2 * cm2);
    vec3 moonRad = vec3(0.009, 0.013, 0.022) * moonVis * moonRim;
    vec3 nightAmb = vec3(0.0016, 0.0026, 0.0056) * uNightFactor;

    float stormMood = (genus == 3) ? 0.94 : 1.0;
    float cuSol = pow(clamp(0.5 + 0.5 * dot(normalize(rd.xz + vec2(1e-5)), normalize(sunDir.xz + vec2(1e-5))), 1e-5, 1.0), 1.15); vec3 alpenglow = mix(mix(vec3(1.0), vec3(1.26, 0.84, 0.60), uSunsetFactor), vec3(1.18, 0.76, 0.86), uDuskFactor * mix(0.24, 1.0, cuSol));
    alpenglow = mix(alpenglow, vec3(1.0), stormDim);
    vec3 sunColEff = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.75, 0.84, 1.0), stormDim);
    vec3 stormAmbTop = vec3(0.10, 0.12, 0.17) * (1.0 - uNightFactor * 0.90);
    vec3 stormAmbBot = vec3(0.045, 0.058, 0.085) * (1.0 - uNightFactor * 0.90);

    vec3 sunRadiance  = sunColEff * alpenglow * (1.04 * 4.0 * PI) * stormMood * sunVis * mix(1.0, 0.03, stormDim);
    vec3 baseZenith   = mix(uAmbientLin * 0.64, vec3(0.50, 0.60, 0.74), 0.26) * stormMood * twiDim * (1.0 - uNightFactor * 0.92);
    vec3 dayUnder     = mix(uAmbientLin * 0.24, horizonLin * 0.28, 0.28 + 0.30 * uSunsetFactor) * mix(1.0, 0.42, uTwilightDark);
    vec3 baseUnder    = dayUnder * (1.0 - uNightFactor * 0.93);
    vec3 skyZenithCol = mix(baseZenith, stormAmbTop, stormDim * 0.82) + nightAmb * 1.15;
    vec3 skyUnderCol  = mix(baseUnder,  stormAmbBot, stormDim * 0.82) + nightAmb * 0.42;



    bool hasSupercell = (supercellDist < 1e8 && supercellCol.a < 0.999);
    vec2 seedCellOff = floor(uCloudSeed.xy * 0.01);
    float spawnCov = (genus == 3) ? clamp(coverage + 0.28, 0.65, 0.96)
                   : (genus == 1) ? clamp(coverage * 0.72, 0.18, 0.42)
                   : coverage;
    float jitterAmt = (genus == 3) ? 0.06 : 0.16;
    float maxAllowedHalf = cellSize * (0.495 - 0.5 * jitterAmt);
    vec3 scDarkAmb = mix(vec3(0.06, 0.08, 0.12), skyUnderCol * 0.62, 0.45) * (1.0 - uNightFactor * 0.88);
    vec3 baseTintUnder = (genus == 1) ? (skyUnderCol * vec3(0.76, 0.84, 1.08))
                       : (skyUnderCol * vec3(0.86, 0.90, 1.12));

    vec3 totalScat = vec3(0.0);
    float totalT = 1.0;

    for (int iter = 0; iter < 16; ++iter) {
        if (totalT < 0.035) break;

        vec2 seededCell = cell + seedCellOff;
        vec3 rnd = cumulusHash32(seededCell);
        if (rnd.x <= spawnCov) {
            vec2 cellCenterXZ = (cell + 0.5) * cellSize + (rnd.yz - 0.5) * (cellSize * jitterAmt) + uCloudWind.xz;

            float cellRain = useRainHandoff ? evalOrganicRainFront(cellCenterXZ, ro.xz) : 0.0;
            float cellKeep = 1.0 - smoothstep(0.10, 0.52, cellRain);

            if (cellKeep > 0.02) {
                float angle = rnd.y * 6.28318530718;
                float cA = cos(angle), sA = sin(angle);
                mat2 rotXZ = mat2(cA, -sA, sA, cA);

                vec3 rnd2 = cumulusHash32(seededCell + vec2(43.1, 79.7) + uCloudSeed.z);
                vec2 mirrorXZ = vec2(rnd2.x > 0.5 ? 1.0 : -1.0, rnd2.y > 0.5 ? 1.0 : -1.0);
                vec3 warpOff = vec3(rnd.z, rnd2.x, rnd2.y) * 4.5;

                int varIdx = int(floor(fract(rnd2.x * 11.3 + rnd2.y * 23.7 + rnd.z * 7.1) * 4.0)) & 3;
                vec4 chanMask = VAR_MASKS[varIdx];
                float baseDens = (genus == 1) ? CONGESTUS_DENS[varIdx] : (genus == 3 ? SC_DENS[varIdx] : CUMULUS_DENS[varIdx]);
                vec3 baseScale = (genus == 1) ? CONGESTUS_SCALES[varIdx] : (genus == 3 ? SC_SCALES[varIdx] : CUMULUS_SCALES[varIdx]);
                float cellDensMult = (uCloudDensityMult * (baseDens / 0.16) * cellKeep) / cSz;

                vec3 stretch = (genus == 3)
                    ? vec3(mix(0.95, 1.12, rnd.z), mix(0.90, 1.12, rnd2.z), mix(0.95, 1.12, rnd2.x))
                    : vec3(mix(0.84, 1.18, rnd.z), mix(0.86, 1.16, rnd2.z), mix(0.84, 1.18, rnd2.x));
                vec3 cloudScale = baseScale * stretch * cSz * (1.0 + cellRain * 0.20);

                // Strictly fit rotated cloud inside its DDA cell (eliminates zenith straight-line cliff seam!)
                vec2 halfExt = vec2(abs(cA) * cloudScale.x + abs(sA) * cloudScale.z,
                                    abs(sA) * cloudScale.x + abs(cA) * cloudScale.z) * 0.5;
                float maxExt = max(halfExt.x, halfExt.y);
                if (maxExt > maxAllowedHalf) {
                    cloudScale.xz *= (maxAllowedHalf / maxExt);
                }

                vec3 invScale = 1.0 / cloudScale;
                float cellBaseY = baseY + (rnd2.z - 0.5) * (genus == 3 ? 12.0 : 22.0);
                vec3 cellOrigin = vec3(cellCenterXZ.x, cellBaseY, cellCenterXZ.y);

                // Transform ray & sun into UVW texture space ONCE per cell -> exact OBB is unit cube [0,1]^3!
                vec3 uvw0 = toUvwDelta(ro - cellOrigin, rotXZ, mirrorXZ, invScale) + vec3(0.5, 0.0, 0.5);
                vec3 dUvw = toUvwDelta(rd, rotXZ, mirrorXZ, invScale);
                vec3 safeDU = vec3(
                    abs(dUvw.x) > 1e-7 ? dUvw.x : (dUvw.x >= 0.0 ? 1e-7 : -1e-7),
                    abs(dUvw.y) > 1e-7 ? dUvw.y : (dUvw.y >= 0.0 ? 1e-7 : -1e-7),
                    abs(dUvw.z) > 1e-7 ? dUvw.z : (dUvw.z >= 0.0 ? 1e-7 : -1e-7)
                );
                vec3 invDU = 1.0 / safeDU;
                vec3 t0v = (vec3(0.0) - uvw0) * invDU;
                vec3 t1v = (vec3(1.0) - uvw0) * invDU;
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
                    float targetStep = mix(7.2, 16.0, clamp(tStart / 2400.0, 0.0, 1.0));
                    int maxSteps = int(clamp(ceil(segLen / targetStep), 26.0, 44.0));
                    float ds = segLen / float(maxSteps);
                    float nearDetail = 1.0 - smoothstep(280.0, 3200.0, tStart);
                    float microStep = mix(4.5, 11.5, clamp(tStart / 2600.0, 0.0, 1.0));
                    float lobeStep = (genus == 1) ? clamp(microStep * 3.8, 24.0, 38.0)
                                   : (genus == 3) ? microStep
                                   : max(microStep * 2.2, 16.0);

                    // Precompute constant UVW sun offsets & exact Chebyshev leap scale once per cell
                    vec3 sunUvwDir = toUvwDelta(sunDir, rotXZ, mirrorXZ, invScale);
                    float sunMax = max(cloudScale.x, max(cloudScale.y, cloudScale.z)) * ((genus == 1) ? 0.64 : 0.60);
                    vec3 lobeSunOff = sunUvwDir * lobeStep;
                    vec3 lobeWorldOff = sunDir * lobeStep;
                    vec3 sunOff0 = sunUvwDir * (0.019 * sunMax);
                    vec3 sunOff1 = sunUvwDir * (0.084 * sunMax);
                    vec3 sunOff2 = sunUvwDir * (0.215 * sunMax);
                    vec3 sunOff3 = sunUvwDir * (0.450 * sunMax);
                    vec4 sunW    = vec4(0.038, 0.092, 0.170, 0.300) * (cellDensMult * sunMax);
                    float invMaxDU = 1.0 / max(max(abs(dUvw.x), abs(dUvw.y)), max(abs(dUvw.z), 1e-6));

                    float canopyAO;
                    float anvilShadowOD = evalAnvilShadowOnPoint(vec3(cellCenterXZ.x, cellBaseY + cloudScale.y * 0.5, cellCenterXZ.y), sunDir, canopyAO);
                    float scShade = clamp(max(canopyAO, smoothstep(0.35, 2.2, anvilShadowOD) * 0.82), 0.0, 1.0);
                    float anvilSunKeep = mix(1.0, 0.20, scShade);
                    vec3 ambTop = mix(skyZenithCol, scDarkAmb, scShade * 0.82);
                    vec3 ambBot = mix(baseTintUnder, scDarkAmb * 0.72, scShade * 0.85);
                    float bounceScale = (0.10 + 0.22 * uSunsetFactor) * (1.0 - max(stormDim, scShade) * 0.88) * (1.0 - uNightFactor * 0.94);
                    float odScale = (genus == 1) ? 1.30 : (genus == 3 ? 1.26 : 1.22);

                    vec3 cloudScat = vec3(0.0);
                    float cloudT = 1.0;
                    float t = tStart + jitter * ds;

                    for (int i = 0; i < 48; ++i) {
                        if (t >= tEnd || cloudT < 0.03) break;
                        float sampleT = min(t + 0.5 * ds, tEnd);
                        vec3 uvw = uvw0 + dUvw * sampleT;

                        // Lossless 32^3 Chebyshev 3D SDF empty-space leap (guaranteed zero density inside leap radius!)
                        float sdfD = dot(textureLod(uCumulusSdf3D, uvw, 0.0), chanMask) * 255.0;
                        if (sdfD >= 2.0) {
                            t += max(ds, ((sdfD - 1.05) * INV_SDF_DIM) * invMaxDU);
                            continue;
                        }

                        vec3 p = ro + rd * sampleT;
                        float nearFade = smoothstep(0.0, 34.0, sampleT);
                        float billowVal;
                        float depthFade = (tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - 16.0, tSceneCap, sampleT)) : 1.0; float d = cumulusSampleUvw(uvw, p, warpOff, chanMask, genus, nearDetail, billowVal) * nearFade * depthFade;

                        if (d <= 0.0012) {
                            t += ds;
                            continue;
                        }

                        float sigmaT = d * cellDensMult;
                        float od = 0.0;
                        float bDummy;

                        float lobeLit = 1.0;
                        if (nearDetail > 0.04 && cloudT > 0.22 && d > 0.035) {
                            float detWeight = (genus == 3) ? nearDetail : (nearDetail * 0.55);
                            float dSun = cumulusSampleUvw(uvw + lobeSunOff, p + lobeWorldOff, warpOff, chanMask, genus, detWeight, bDummy);
                            float odMul = (genus == 3) ? 1.45 : (genus == 1 ? 1.15 : 1.22);
                            od += dSun * cellDensMult * lobeStep * odMul;
                            if (genus == 1)      lobeLit = clamp(1.0 + (d - dSun) * 1.15 * nearDetail, 0.42, 1.38);
                            else if (genus == 3) lobeLit = clamp(1.0 + (d - dSun) * 0.95 * nearDetail, 0.44, 1.36);
                            else                 lobeLit = clamp(1.0 + (d - dSun) * 1.10 * nearDetail, 0.44, 1.36);
                        }

                        // Exact 4-tap macro sun march directly in UVW space (zero matrix/rot/div ops!)
                        float s0 = sampleHeroRaw(uvw + sunOff0, chanMask);
                        float s1 = sampleHeroRaw(uvw + sunOff1, chanMask);
                        float s2 = sampleHeroRaw(uvw + sunOff2, chanMask);
                        float s3 = sampleHeroRaw(uvw + sunOff3, chanMask);
                        od += dot(vec4(s0, s1, s2, s3), sunW);

                        if (genus == 1)      lobeLit = clamp(lobeLit * clamp(1.0 + (d - s0) * 0.48, 0.72, 1.22), 0.38, 1.42);
                        else if (genus == 0) lobeLit = clamp(lobeLit * clamp(1.0 + (d - s0) * 0.45, 0.74, 1.20), 0.38, 1.40);

                        float totalOd = od * odScale + anvilShadowOD;
                        float e3 = exp(-totalOd * 0.125);
                        float e2 = e3 * e3;
                        float e1 = e2 * e2;
                        float e0 = e1 * e1;
                        vec4 odExp = vec4(e0, e1, e2, e3);
                        float ms = dot(phase4, odExp);
                        float midExp = e1 * e2;
                        float powder = 1.0 - powderAngle * exp(-d * 6.5);
                        float silverBoost = 1.0 + silverCoeff * midExp;

                        float litMask = clamp(midExp * lobeLit, 0.0, 1.0);
                        vec3 directTint = (genus == 3) ? mix(vec3(0.86, 0.91, 1.04), vec3(1.03, 1.00, 0.95), litMask)
                            : mix(vec3(0.82, 0.88, 1.05), vec3(1.03, 1.00, 0.94), litMask);
                        vec3 direct = sunRadiance * directTint * ms * powder * lobeLit * silverBoost * anvilSunKeep + moonRad * odExp.y;

                        float hFrac = clamp(uvw.y, 0.0, 1.0);
                        float hCurve = mix(sqrt(hFrac), hFrac, 0.42);
                        float uAo = clamp(d * 0.62, 0.0, 0.66);
                        float creviceAO = mix(0.72, 1.06, smoothstep(0.14, 0.86, billowVal)) * mix(0.58, 1.0, 1.0 - uAo * (0.47 + 0.24 * uAo));
                        vec3 ambient = mix(ambBot, ambTop, hCurve) * creviceAO * (0.36 + 0.64 * odExp.y);

                        vec3 bounce = vec3(0.0);
                        if (genus != 3) {
                            float edgeThin = (1.0 - smoothstep(0.04, 0.50, d)) * (1.0 - smoothstep(0.0, 0.46, hFrac));
                            bounce = horizonLin * bounceScale * edgeThin;
                        }

                        // Exact algebraic sigmaT cancellation: (S * sigmaT * (1 - stepT)) / sigmaT == S * (1 - stepT)
                        float stepT = exp(-sigmaT * ds);
                        cloudScat += (direct + ambient + bounce) * (cloudT * (1.0 - stepT));
                        cloudT *= stepT;
                        t += ds;
                    }

                    float farFade = 1.0 - smoothstep(maxFarDist - 2400.0, maxFarDist - 120.0, tStart);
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
    vec2 uvXZ = (p.xz + uCloudSeed.xy - uCloudWind.xz * 0.45) / tile;
    vec4 s = textureLod(uOvercastHero3D, vec3(uvXZ.x, h, uvXZ.y), 0.0);
    float blend = 0.5 + 0.5 * sin(uvXZ.x * 1.7 + uvXZ.y * 1.3);
    float d = isNimbo ? mix(s.b, s.a, blend) : mix(s.r, s.g, blend);
    if (isNimbo && d > 0.02) {
        float det = textureLod(uCloudDetail3D, (p - uCloudWind * 0.45) * 0.0055, 0.0).r;
        d = clamp(d * mix(0.68, 1.24, det), 0.0, 1.0);
    }
    return d * frontMask;
}

vec4 renderOvercastVdbLayer(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, bool isNimbo, float yLow, float deckCov, bool useFront, float tSceneCap) {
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
        tFar = min(tFar, tSceneCap);
    if (tFar <= tNear) return vec4(0.0, 0.0, 0.0, 1.0);

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float sunVis = smoothstep(-0.10, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.92) * mix(1.0, 0.34, uTwilightDark * 0.85);

    float baseDens = (isNimbo ? 0.095 : 0.048) * (uCloudDensityMult / 0.16) * clamp(deckCov, 0.08, 1.0);
    vec3 stormHoriz = isNimbo ? mix(horizonLin, vec3(0.052, 0.072, 0.122) * (1.0 - uNightFactor * 0.88), 0.78) : horizonLin;
    vec3 nightAmb = vec3(0.0020, 0.0032, 0.0065) * uNightFactor;

    vec3 sunRad, skyTop, skyBot;
    if (isNimbo) {
        vec3 nimboSun = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.72, 0.82, 0.98), 0.92);
        sunRad = nimboSun * (0.06 * 4.0 * PI) * sunVis;
        skyTop = mix(uAmbientLin * 0.50, vec3(0.42, 0.48, 0.56), 0.25) * (1.0 - uNightFactor * 0.92) + nightAmb * 1.1;
        skyBot = mix(uAmbientLin * 0.14, stormHoriz * 0.36, 0.45) * (1.0 - uNightFactor * 0.92) + nightAmb * 0.45;
    } else {
        sunRad = uSunLin * (0.92 * 4.0 * PI) * sunVis;
        skyTop = mix(horizonLin * 0.96, vec3(0.76, 0.80, 0.86) * (1.0 - uNightFactor * 0.92), 0.35) + nightAmb * 1.1;
        skyBot = mix(horizonLin * 0.66, uAmbientLin * 0.56, 0.34) * (1.0 - uNightFactor * 0.90) + nightAmb * 0.65;
    }

    const float sunFrac[3] = float[3](0.12, 0.36, 0.78);
    vec3 accum = vec3(0.0);
    float trans = 1.0;

    float t = tNear;
    for (int i = 0; i < 32; ++i) {
        if (t >= tFar || trans < 0.025) break;
        float ds = clamp(13.0 + (t - tNear) * 0.062, 13.0, 74.0);
        float stepLen = min(ds, tFar - t);
        float sampleT = t + jitter * stepLen;
        vec3 p = ro + rd * sampleT;
        float depthFade = (tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - 16.0, tSceneCap, sampleT)) : 1.0;
        float d = sampleOvercastVdb(p, ro, yLow, thick, isNimbo, useFront) * smoothstep(0.0, 28.0, sampleT) * depthFade;
        float sigmaT = d * baseDens;
        if (sigmaT > 1e-4) {
            float od = 0.0;
            float prevD = 0.0;
            for (int s = 0; s < 3; ++s) {
                float sd = sunFrac[s] * thick * 1.10;
                float mid = 0.5 * (prevD + sd);
                float w = sd - prevD;
                prevD = sd;
                od += sampleOvercastVdb(p + sunDir * mid, ro, yLow, thick, isNimbo, useFront) * baseDens * w;
            }

            float e3 = exp(-od * (1.05 * 0.125));
            float e2 = e3 * e3;
            float e1 = e2 * e2;
            vec4 odExp = vec4(e1 * e1, e1, e2, e3);
            vec3 direct = sunRad * dot(phase4, odExp);
            vec2 dXZ = p.xz - ro.xz;
            float altApprox = p.y + dot(dXZ, dXZ) * (0.5 / PLANET_R);
            float hFrac = clamp((altApprox - yLow) / thick, 0.0, 1.0);
            float hCurve = mix(sqrt(hFrac), hFrac, 0.50);
            vec3 ambient = mix(skyBot, skyTop, hCurve) * (0.42 + 0.58 * odExp.y);

            // Exact algebraic sigmaT cancellation
            float stepT = exp(-sigmaT * stepLen);
            accum += (direct + ambient) * (trans * (1.0 - stepT));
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
// SOLITARY MONUMENTAL SUPERCELL CUMULONIMBUS (Affine UVW + 32^3 SDF Leaping)
// ============================================================================
float supercellSampleUvw(vec3 uvw, vec3 worldP, vec4 chanMask, float nearDetail, out float outBillow) {
    outBillow = 1.0;
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) return 0.0;
    float d = dot(textureLod(uStormHero3D, uvw, 0.0), chanMask);
    if (d > 0.002) {
        float detMacro = textureLod(uCloudDetail3D, uvw * 2.35 + vec3(0.7, 1.3, 2.1), 0.0).r;
        float detMid   = (nearDetail > 0.08)
            ? textureLod(uCloudDetail3D, (worldP - uCloudWind * 0.45) * 0.0012, 0.0).r
            : detMacro;
        float billow = mix(detMacro, detMacro * 0.86 + detMid * 0.14, nearDetail);
        outBillow = billow;

        float hFrac = clamp(uvw.y, 0.0, 1.0);
        float towerBand = smoothstep(0.14, 0.38, hFrac) * (1.0 - 0.45 * smoothstep(0.70, 0.92, hFrac));
        float hTight = mix(0.15, 0.30, towerBand);
        float erode = mix(0.16, hTight, nearDetail) * (1.0 - smoothstep(0.04, 0.95, d));
        float cut = (1.0 - billow) * erode;
        float remapped = clamp((d - cut) / max(1.0 - cut, 0.18), 0.0, 1.0);
        float condHigh = mix(0.70, 0.56, towerBand);
        d = smoothstep(0.01, condHigh, remapped) * mix(0.90, 1.12, billow);
        float boxFeather = smoothstep(0.0, 0.07, uvw.x) * smoothstep(1.0, 0.93, uvw.x)
                         * smoothstep(0.0, 0.07, uvw.z) * smoothstep(1.0, 0.93, uvw.z)
                         * smoothstep(1.0, 0.94, uvw.y);
        d *= boxFeather;
    }
    return d;
}

vec4 evalSupercellRainShaft(vec3 ro, vec3 rd, vec3 center, vec3 horizLin, out float shaftDist, float tSceneCap) {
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
    if (tMid >= tSceneCap) return vec4(0.0, 0.0, 0.0, 1.0);
    float hitY = ro.y + rd.y * tMid;
    if (hitY > center.y + 30.0 || hitY < -40.0) return vec4(0.0, 0.0, 0.0, 1.0);

    float radial = 1.0 - smoothstep(shaftR * 0.18, shaftR, perp);
    float vert = (1.0 - smoothstep(center.y - 45.0, center.y + 30.0, hitY)) * smoothstep(-20.0, 55.0, hitY);
    vec2 hitXZ = ro.xz + rd.xz * tMid;
    float streak = textureLod(uCloudWeatherMap, vec2((hitXZ.x + hitXZ.y) * 0.0020, hitY * 0.0004), 0.0).g;
    float depthFade = (tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - 45.0, tSceneCap, tMid)) : 1.0;
    float alpha = radial * vert * mix(0.45, 1.0, streak) * 0.46 * uSupercellActive * exp(-tMid * 0.00009) * depthFade;
    if (alpha > 0.005) shaftDist = tMid;
    vec3 col = mix(vec3(0.06, 0.08, 0.12), horizLin * 0.42, 0.35) * (1.0 - uNightFactor * 0.88);
    return vec4(col * alpha, 1.0 - alpha);
}

vec4 renderSingleSupercell(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, float overcastDim, out float outHitDist, float tSceneCap) {
    outHitDist = 1e9;
    if (uSupercellActive <= 0.01) return vec4(0.0, 0.0, 0.0, 1.0);



    int vIdx = uSupercellVariant & 3;
    float scSz = clamp(uCloudSizeMult, 0.6, 1.8);
    vec3 cloudScale = ANVIL_SCALES[vIdx] * scSz;
    vec3 invScale = 1.0 / cloudScale;
    vec4 chanMask = VAR_MASKS[vIdx];

    vec3 uvw0 = (ro - uSupercellPos) * invScale + vec3(0.5, 0.0, 0.5);
    vec3 dUvw = rd * invScale;
    vec3 safeDU = vec3(
        abs(dUvw.x) > 1e-7 ? dUvw.x : (dUvw.x >= 0.0 ? 1e-7 : -1e-7),
        abs(dUvw.y) > 1e-7 ? dUvw.y : (dUvw.y >= 0.0 ? 1e-7 : -1e-7),
        abs(dUvw.z) > 1e-7 ? dUvw.z : (dUvw.z >= 0.0 ? 1e-7 : -1e-7)
    );
    vec3 invDU = 1.0 / safeDU;
    vec3 t0v = (vec3(0.0) - uvw0) * invDU;
    vec3 t1v = (vec3(1.0) - uvw0) * invDU;
    float tStart = max(max(min(t0v.x, t1v.x), max(min(t0v.y, t1v.y), min(t0v.z, t1v.z))), 0.0);
    float tEnd   = min(min(min(max(t0v.x, t1v.x), min(max(t0v.y, t1v.y), max(t0v.z, t1v.z))), 24000.0), tSceneCap);

    float shaftDist;
    vec4 shaft = evalSupercellRainShaft(ro, rd, uSupercellPos, horizonLin, shaftDist, tSceneCap);
    if (tEnd <= tStart) {
        outHitDist = shaftDist;
        return shaft;
    }

    outHitDist = min(shaftDist, mix(tStart, tEnd, 0.35));

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uCloudFrameIdx & 15) * 0.61803398875);
    float cosTheta = dot(rd, sunDir);
    vec4 phase4 = precomputeCloudPhase4(cosTheta);
    float scStorm = clamp(max(overcastDim, uRainMorph), 0.0, 1.0);
    float scCt = max(cosTheta, 0.0);
    float scCt2 = scCt * scCt;
    float silverCoeff = (0.24 + 0.30 * uSunsetFactor) * (scCt2 * scCt2 * scCt) * (1.0 - scStorm);
    float powderAngle = 0.54 * smoothstep(-0.32, 0.56, -cosTheta);
    float twiDim = mix(1.0, 0.24, uTwilightDark);
    float sunVis = smoothstep(-0.17, 0.04, sunDir.y) * (1.0 - uNightFactor * 0.94) * mix(1.0, 0.34, uTwilightDark * 0.85);
    vec3 moonDir = -sunDir;
    float moonVis = smoothstep(0.02, 0.25, moonDir.y) * uNightFactor;
    float scCm = max(dot(rd, moonDir), 0.0);
    float scCm2 = scCm * scCm;
    vec3 moonRad = vec3(0.009, 0.013, 0.022) * moonVis * (0.25 + 0.75 * (scCm2 * scCm2));

    vec3 alpenglow = mix(mix(vec3(1.0), vec3(1.26, 0.84, 0.58), uSunsetFactor), vec3(1.20, 0.62, 0.90), uDuskFactor);
    alpenglow = mix(alpenglow, vec3(1.0), scStorm);
    vec3 scSunLin = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))) * vec3(0.74, 0.84, 1.0), scStorm);
    vec3 nightAmb = vec3(0.0016, 0.0026, 0.0056) * uNightFactor;
    vec3 sunRadiance = scSunLin * alpenglow * (0.96 * 4.0 * PI) * sunVis * mix(1.0, 0.04, scStorm);
    vec3 scStormTop = vec3(0.11, 0.13, 0.18) * (1.0 - uNightFactor * 0.90);
    vec3 baseScTop = mix(uAmbientLin * 0.68, vec3(0.54, 0.64, 0.78), 0.26) * twiDim * (1.0 - uNightFactor * 0.92);
    vec3 skyZenithCol = mix(baseScTop, scStormTop, scStorm * 0.88) + nightAmb * 1.15;

    float sunsetClean = uSunsetFactor * (1.0 - scStorm);
    vec3 coolBellyDay    = skyZenithCol * vec3(0.19, 0.24, 0.35);
    vec3 coolBellySunset = vec3(0.036, 0.044, 0.120) * (1.0 - uNightFactor * 0.90);
    vec3 stormBelly = mix(coolBellyDay, coolBellySunset, sunsetClean) + nightAmb * 0.40;
    vec3 anvilSky   = mix(skyZenithCol * 0.88, vec3(0.24, 0.22, 0.44) * (1.0 - uNightFactor * 0.90), sunsetClean * 0.85);
    vec3 bounceCol  = mix(horizonLin * 0.06, vec3(0.10, 0.06, 0.14), uSunsetFactor) * (1.0 - scStorm * 0.85) * (1.0 - uNightFactor * 0.94);

    float segLen = tEnd - tStart;
    float scTarget = mix(42.0, 78.0, clamp(tStart / 12000.0, 0.0, 1.0));
    int scSteps = int(clamp(ceil(segLen / scTarget), 46.0, 62.0));
    float ds = segLen / float(scSteps);
    float scNearDetail = 1.0 - smoothstep(2600.0, 14500.0, tStart);
    float cellDens = (0.036 / scSz) * (uCloudDensityMult / 0.16) * uSupercellActive;
    float maxDim = max(cloudScale.x, max(cloudScale.y, cloudScale.z));
    float lobeStep = clamp(maxDim * 0.026, 65.0, 115.0);
    float sunMax = maxDim * 0.58;

    vec3 sunUvwDir = sunDir * invScale;
    vec3 lobeSunOff = sunUvwDir * lobeStep;
    vec3 lobeWorldOff = sunDir * lobeStep;
    vec3 sunOff0 = sunUvwDir * (0.0175 * sunMax);
    vec3 sunOff1 = sunUvwDir * (0.0775 * sunMax);
    vec3 sunOff2 = sunUvwDir * (0.2100 * sunMax);
    vec3 sunOff3 = sunUvwDir * (0.4600 * sunMax);
    vec4 sunW    = vec4(0.035, 0.085, 0.180, 0.320) * (cellDens * sunMax);
    float invMaxDU = 1.0 / max(max(abs(dUvw.x), abs(dUvw.y)), max(abs(dUvw.z), 1e-6));

    vec3 cloudScat = vec3(0.0);
    float cloudT = 1.0;
    float t = tStart + jitter * ds;

    for (int i = 0; i < 66; ++i) {
        if (t >= tEnd || cloudT < 0.02) break;
        float sampleT = min(t + 0.5 * ds, tEnd);
        vec3 uvw = uvw0 + dUvw * sampleT;

        float sdfD = dot(textureLod(uStormSdf3D, uvw, 0.0), chanMask) * 255.0;
        if (sdfD >= 2.0) {
            t += max(ds, ((sdfD - 1.05) * INV_SDF_DIM) * invMaxDU);
            continue;
        }

        vec3 p = ro + rd * sampleT;
        float billowVal;
        float depthFade = (tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - 24.0, tSceneCap, sampleT)) : 1.0; float d = supercellSampleUvw(uvw, p, chanMask, scNearDetail, billowVal) * smoothstep(0.0, 40.0, sampleT) * depthFade;
        if (d <= 0.001) {
            t += ds;
            continue;
        }

        float sigmaT = d * cellDens;
        float od = 0.0;
        float bDummy;

        float lobeLit = 1.0;
        if (cloudT > 0.05) {
            float dSun = supercellSampleUvw(uvw + lobeSunOff, p + lobeWorldOff, chanMask, scNearDetail * 0.55, bDummy);
            od += dSun * cellDens * lobeStep * 1.25;
            lobeLit = clamp(1.0 + (d - dSun) * 1.35, 0.34, 1.42);
        }

        float s0 = sampleStormRaw(uvw + sunOff0, chanMask);
        float s1 = sampleStormRaw(uvw + sunOff1, chanMask);
        float s2 = sampleStormRaw(uvw + sunOff2, chanMask);
        float s3 = sampleStormRaw(uvw + sunOff3, chanMask);
        od += dot(vec4(s0, s1, s2, s3), sunW);
        lobeLit = clamp(lobeLit * clamp(1.0 + (d - s0) * 0.50, 0.68, 1.25), 0.32, 1.48);

        float hFrac = clamp(uvw.y, 0.0, 1.0);
        float anvilBoost = smoothstep(0.42, 0.85, hFrac);
        float totalOd = od * mix(1.62, 1.34, anvilBoost);

        float e3 = exp(-totalOd * 0.125);
        float e2 = e3 * e3;
        float e1 = e2 * e2;
        vec4 odExp = vec4(e1 * e1, e1, e2, e3);
        float ms = dot(phase4, odExp);
        float midExp = e1 * e2;
        float powder = 1.0 - powderAngle * exp(-d * 6.5);
        float silver = 1.0 + silverCoeff * midExp;
        float litMask = clamp(midExp * lobeLit, 0.0, 1.0);

        float verticalSunGate = mix(0.24, 1.30, smoothstep(0.16, 0.76, hFrac));
        vec3 dayTint = mix(vec3(0.72, 0.80, 1.04), vec3(1.04, 1.01, 0.95), litMask);
        vec3 sunsetTint = mix(vec3(0.42, 0.46, 0.82), vec3(1.42, 0.78, 0.36), clamp(litMask * (0.45 + 0.75 * anvilBoost), 0.0, 1.0));
        vec3 directTint = mix(dayTint, sunsetTint, sunsetClean);
        vec3 direct = sunRadiance * directTint * ms * powder * lobeLit * silver * verticalSunGate + moonRad * odExp.y;

        float uAo = clamp(d * 0.66, 0.0, 0.66);
        float creviceAO = mix(0.74, 1.06, smoothstep(0.15, 0.85, billowVal)) * mix(0.52, 1.0, 1.0 - uAo * (0.47 + 0.24 * uAo));
        float ah = smoothstep(0.08, 0.88, hFrac);
        float ambVert = ah * mix(1.0, ah, 0.30);
        vec3 ambient = mix(stormBelly, anvilSky, ambVert) * creviceAO * (0.28 + 0.72 * odExp.y);

        float edgeThin = (1.0 - smoothstep(0.03, 0.40, d)) * (1.0 - smoothstep(0.0, 0.25, hFrac));
        vec3 bounce = bounceCol * edgeThin;

        // Exact algebraic sigmaT cancellation
        float stepT = exp(-sigmaT * ds);
        cloudScat += (direct + ambient + bounce) * (cloudT * (1.0 - stepT));
        cloudT *= stepT;
        t += ds;
    }

    float farFade = 1.0 - smoothstep(19000.0, 24000.0, tStart);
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
    vec2 pXZ = xz + uCloudSeed.xy;
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 6) {
        vec2 uv = (pXZ - w * 0.55) / 3200.0;
        vec4 m = texture(uMidClouds2D, uv);
        float lane = texture(uCloudWeatherMap, uv * 0.34 + vec2(0.13, 0.41)).a;
        float skyLanes = smoothstep(0.28, 0.76, lane);
        float d = pow(clamp(m.r, 1e-5, 1.0), 1.22) * skyLanes;
        return vec2(d, m.g * skyLanes);
    } else if (genus == 7) {
        vec2 uv = (pXZ - w * 0.45) / 5200.0;
        vec4 m = texture(uMidClouds2D, uv);
        return vec2(clamp(m.b * (0.82 + 0.36 * m.a), 0.0, 1.0), m.b);
    } else if (genus == 8) {
        vec2 uv = (pXZ - w * 0.85) / 5400.0;
        float r0 = texture(uHighClouds2D, uv).r;
        float r1 = texture(uHighClouds2D, uv + vec2(0.0045, -0.0028)).r;
        float softR = smoothstep(0.16, 0.90, r0 * 0.65 + r1 * 0.35);
        float patchNoise = texture(uCloudWeatherMap, uv * 0.38 + vec2(0.47, 0.19)).a;
        float patchMask = smoothstep(0.32, 0.78, patchNoise);
        float d = softR * patchMask;
        return vec2(d, d);
    } else if (genus == 9) {
        float g = texture(uHighClouds2D, (pXZ - w * 1.10) / 6200.0).g;
        return vec2(g, g);
    } else {
        vec2 uv = (pXZ - w * 1.35) / 6800.0;
        vec2 off = vec2(0.0042, -0.0030);
        vec4 h0 = texture(uHighClouds2D, uv);
        vec4 h1 = texture(uHighClouds2D, uv + off);
        vec4 h2 = texture(uHighClouds2D, uv - off);
        float primary = h0.b * 0.48 + (h1.b + h2.b) * 0.26;
        float wisps   = h0.a * 0.50 + (h1.a + h2.a) * 0.25;
        float macro   = smoothstep(0.18, 0.78, texture(uCloudWeatherMap, uv * 1.35 + vec2(0.21, 0.67)).a);
        float c = pow(clamp(primary + wisps * 0.52, 1e-5, 1.0), 1.30) * mix(0.35, 1.0, macro);
        return vec2(c, primary);
    }
}

// Height-only helper for sun-offset bump tap (skips unused weather-map fetch & pow on Cirrus/Ac!)
float sampleHighMidHeight(vec2 xz, int genus) {
    vec2 pXZ = xz + uCloudSeed.xy;
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 6) {
        vec2 uv = (pXZ - w * 0.55) / 3200.0;
        float lane = texture(uCloudWeatherMap, uv * 0.34 + vec2(0.13, 0.41)).a;
        return texture(uMidClouds2D, uv).g * smoothstep(0.28, 0.76, lane);
    } else if (genus == 7) {
        return texture(uMidClouds2D, (pXZ - w * 0.45) / 5200.0).b;
    } else if (genus == 8) {
        vec2 uv = (pXZ - w * 0.85) / 5400.0;
        float r0 = texture(uHighClouds2D, uv).r;
        float r1 = texture(uHighClouds2D, uv + vec2(0.0045, -0.0028)).r;
        float softR = smoothstep(0.16, 0.90, r0 * 0.65 + r1 * 0.35);
        float patchMask = smoothstep(0.32, 0.78, texture(uCloudWeatherMap, uv * 0.38 + vec2(0.47, 0.19)).a);
        return softR * patchMask;
    } else if (genus == 9) {
        return texture(uHighClouds2D, (pXZ - w * 1.10) / 6200.0).g;
    } else {
        vec2 uv = (pXZ - w * 1.35) / 6800.0;
        vec2 off = vec2(0.0042, -0.0030);
        return texture(uHighClouds2D, uv).b * 0.48
             + (texture(uHighClouds2D, uv + off).b + texture(uHighClouds2D, uv - off).b) * 0.26;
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

vec4 evalHighCloudLayer(vec3 ro, vec3 rd, vec3 sunDir, float cosTheta, vec3 horizLin, int genus, float yLayer, float opacityMult, float overcastDim, float tSceneCap) {
    float baseOp = (genus == 6) ? 0.72 : (genus == 7 ? 0.74 : (genus == 8 ? 0.60 : (genus == 9 ? 0.48 : 0.70)));
    float t = intersectSkyShell(ro.y, rd.y, yLayer);
    if (t <= 0.0 || t > 22000.0 || t >= tSceneCap) return vec4(0.0, 0.0, 0.0, 1.0);

    vec2 xz = ro.xz + rd.xz * t;
    vec2 dh = sampleHighMidMap(xz, genus);
    float d = dh.x;
    if (d <= 0.004) return vec4(0.0, 0.0, 0.0, 1.0);
    float hSun = sampleHighMidHeight(xz + sunDir.xz * 42.0, genus);
    float bumpAmt = (genus >= 8) ? 0.55 : 1.35;
    float lit = clamp(0.74 + (dh.y - hSun) * bumpAmt, 0.32, 1.28);

    float stormDim = clamp(max(overcastDim, uRainMorph), 0.0, 1.0);
    float sunVis = smoothstep(-0.16, 0.03, sunDir.y) * (1.0 - uNightFactor * 0.90) * mix(1.0, 0.04, stormDim);
    float phase = 0.65 + 0.45 * hgPhase(cosTheta, 0.58);
    float hmP = max(dot(rd, -sunDir), 0.0);
    float hm2 = hmP * hmP;
    float mRim = 0.25 + 0.75 * (hm2 * hm2);
    vec3 moonLit = vec3(0.006, 0.009, 0.016) * mRim * smoothstep(0.02, 0.25, -sunDir.y) * uNightFactor;
    float hiSol = pow(clamp(0.5 + 0.5 * dot(normalize(rd.xz + vec2(1e-5)), normalize(sunDir.xz + vec2(1e-5))), 1e-5, 1.0), 1.15); vec3 hiTint = mix(mix(vec3(1.0), vec3(1.34, 0.80, 0.64), uSunsetFactor), vec3(1.22, 0.80, 0.90), uDuskFactor * mix(0.22, 1.0, hiSol));
    hiTint = mix(hiTint, vec3(1.0), stormDim);
    vec3 hiSun = mix(uSunLin, vec3(dot(uSunLin, vec3(0.28, 0.34, 0.38))), stormDim);
    vec3 direct = hiSun * hiTint * lit * phase * 0.96 * sunVis + moonLit;
    vec3 baseAmb = mix(uAmbientLin * 0.70, vec3(0.85, 0.90, 0.98), 0.35) * mix(1.0, 0.24, uTwilightDark) * (1.0 - uNightFactor * 0.86);
    vec3 stormAmb = vec3(0.11, 0.13, 0.18) * (1.0 - uNightFactor * 0.88);
    vec3 amb = mix(baseAmb, stormAmb, stormDim * 0.82) + vec3(0.0018, 0.0030, 0.0062) * uNightFactor;
    vec3 col = direct + amb;

    if (genus == 9 && cosTheta > 0.84 && cosTheta < 0.975) {
        float ang = acos(clamp(cosTheta, -1.0, 1.0));
        float hR = (ang - 0.376) / 0.024;
        float hG = (ang - 0.386) / 0.026;
        float hB = (ang - 0.398) / 0.030;
        float haloR = exp(-(hR * hR));
        float haloG = exp(-(hG * hG));
        float haloB = exp(-(hB * hB));
        vec3 haloCol = vec3(haloR * 1.15, haloG * 1.05, haloB * 1.10) * uSunLin * 0.95 * sunVis;
        col += haloCol * smoothstep(0.05, 0.25, d);
    }

    float fade = smoothstep(0.025, 0.14, rd.y) * exp(-t * 0.000085) * ((tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - 24.0, tSceneCap, t)) : 1.0);
    float nightAlpha = mix(1.0, 0.58, uNightFactor);
    float alpha = clamp(d * baseOp * opacityMult * nightAlpha * fade, 0.0, 0.86);
    vec3 finalCol = mix(horizLin, col, exp(-t * 0.000095));
    return vec4(finalCol * alpha, 1.0 - alpha);
}

vec4 evalRainCurtains(vec3 ro, vec3 rd, float yLow, vec3 horizLin, bool useFront, float tSceneCap) {
    if (ro.y > yLow || rd.y > 0.48 || rd.y < -0.15) return vec4(0.0, 0.0, 0.0, 1.0);
    float maxT = useFront ? 6500.0 : 2200.0;
    float tMid = clamp((yLow - 60.0 - ro.y) / max(rd.y, 0.03), 140.0, maxT);
    if (tMid >= tSceneCap) return vec4(0.0, 0.0, 0.0, 1.0);
    vec2 xz = ro.xz + rd.xz * tMid;
    float frontMask = useFront ? evalOrganicRainFront(xz, ro.xz) : 1.0;
    if (frontMask <= 0.02) return vec4(0.0, 0.0, 0.0, 1.0);

    float hitY = ro.y + rd.y * tMid;
    vec2 sampleXZ = xz + uCloudSeed.xy - uCloudWind.xz * 0.35;
    float az = atan(rd.z, rd.x) * (1.0 / (2.0 * PI));
    float shaft = textureLod(uCloudWeatherMap, vec2(az * 24.0 + uCloudSeed.z * 0.13 + hitY * 0.0006, hitY * 0.0012 + uTime * 0.16), 0.0).g;
    float macro = textureLod(uCloudWeatherMap, sampleXZ * 0.00022, 0.0).a;
    float depthFade = (tSceneCap < 1e8) ? (1.0 - smoothstep(tSceneCap - max(45.0, tSceneCap * 0.18), tSceneCap, tMid)) : 1.0;
    float mask = smoothstep(0.36, 0.80, shaft * macro * 1.65) * (1.0 - smoothstep(0.04, 0.48, rd.y)) * smoothstep(-0.12, 0.02, rd.y) * frontMask * depthFade;
    float alpha = mask * 0.46 * exp(-tMid * 0.00024);
    vec3 rainCol = mix(uAmbientLin * 0.24, horizLin * 0.34, 0.5) * (1.0 - uNightFactor * 0.86);
    return vec4(rainCol * alpha, 1.0 - alpha);
}

vec4 raymarchClouds(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, float overcastDim, float tSceneCap) {
    float cosTheta = dot(rd, sunDir);

    if (uCloudGenus == 11 || uCloudGenus == 2) {
        bool rainActive = (uCloudGenus == 11) && (uFrontStrength > 0.01 || uRainMorph > 0.01);
        vec3 col = vec3(0.0);
        float trans = 1.0;

        // Correct front-to-back order: 162m Nimbostratus rain deck sits below 210m fair clouds,
        // preventing puffs from floating in front of storms & legally culling upper clouds when opaque!
        bool rainDeckBelow = rainActive && (ro.y < 168.0);
        if (rainDeckBelow) {
            vec3 stormH = mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78);
            vec4 curtains = evalRainCurtains(ro, rd, 168.0, stormH, true, tSceneCap);
float cHorizFade = smoothstep(-0.04, 0.08, rd.y) * smoothstep(0.0, 22.0, 168.0 - ro.y);
curtains = vec4(curtains.rgb * cHorizFade, mix(1.0, curtains.a, cHorizFade));
            vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, true, 162.0, 0.96, true, tSceneCap);
            col = curtains.rgb + curtains.a * deck.rgb;
            trans = curtains.a * deck.a;
        }

        if (trans > 0.05) {
            float supercellDist;
            vec4 supercell = renderSingleSupercell(ro, rd, sunDir, horizonLin, overcastDim, supercellDist, tSceneCap);

            bool supercellInserted = false;
            vec4 low = vec4(0.0, 0.0, 0.0, 1.0);
            if (!(rainActive && uRainMorph > 0.52) && (uLowGenus == 0 || uLowGenus == 1 || uLowGenus == 3)) {
                low = renderCumulusHeroLayer(
                    ro, rd, sunDir, horizonLin,
                    uLowGenus, uLowAlt, uLowCov, overcastDim, rainActive,
                    supercell, supercellDist, supercellInserted, tSceneCap
                );
            } else if (uLowGenus == 4 || uLowGenus == 5) {
                low = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uLowGenus == 5, uLowAlt, uLowCov, false, tSceneCap);
            }

            vec3 uCol = low.rgb;
            float uT = low.a;
            if (!supercellInserted && supercell.a < 0.999) {
                uCol += uT * supercell.rgb;
                uT *= supercell.a;
            }
            col += trans * uCol;
            trans *= uT;
        }

        if (rainActive && !rainDeckBelow && trans > 0.025) {
            vec3 stormH = mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78);
            vec4 curtains = evalRainCurtains(ro, rd, 168.0, stormH, true, tSceneCap);
float cHorizFade = smoothstep(-0.04, 0.08, rd.y) * smoothstep(0.0, 22.0, 168.0 - ro.y);
curtains = vec4(curtains.rgb * cHorizFade, mix(1.0, curtains.a, cHorizFade));
            vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, true, 162.0, 0.96, true, tSceneCap);
            col += trans * (curtains.rgb + curtains.a * deck.rgb);
            trans *= curtains.a * deck.a;
        }

        if (trans > 0.03 && uMidGenus >= 6 && uMidOpacity > 0.01) {
            vec4 mid = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uMidGenus, uMidAlt, uMidOpacity, overcastDim, tSceneCap);
            col += trans * mid.rgb;
            trans *= mid.a;
        }
        if (trans > 0.03 && uHighGenus >= 8 && uHighOpacity > 0.01) {
            vec4 high = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uHighGenus, uHighAlt, uHighOpacity, overcastDim, tSceneCap);
            col += trans * high.rgb;
            trans *= high.a;
        }
        return vec4(col, trans);
    }

    if (uCloudGenus == 0 || uCloudGenus == 1 || uCloudGenus == 3) {
        bool dummy;
        return renderCumulusHeroLayer(
            ro, rd, sunDir, horizonLin,
            uCloudGenus, uCloudAltLow, uCloudCoverage, overcastDim, false,
            vec4(0.0, 0.0, 0.0, 1.0), 1e9, dummy, tSceneCap
        );
    }

    if (uCloudGenus == 4 || uCloudGenus == 5) {
        vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uCloudGenus == 5, uCloudAltLow, clamp(uCloudCoverage + 0.35, 0.25, 1.0), false, tSceneCap);
        if (uCloudGenus == 5) {
            vec3 stormH = mix(horizonLin, vec3(0.09, 0.11, 0.16) * (1.0 - uNightFactor * 0.88), 0.78);
            vec4 rain = evalRainCurtains(ro, rd, uCloudAltLow, stormH, false, tSceneCap);
float rHorizFade = smoothstep(-0.04, 0.08, rd.y) * smoothstep(0.0, 22.0, uCloudAltLow - ro.y);
rain = vec4(rain.rgb * rHorizFade, mix(1.0, rain.a, rHorizFade));
            return vec4(rain.rgb * 0.65 + deck.rgb * rain.a, deck.a * rain.a);
        }
        return deck;
    }

    if (uCloudGenus >= 6 && uCloudGenus <= 10) {
        float manualY = (uCloudGenus == 6) ? 700.0 : (uCloudGenus == 7 ? 640.0 : (uCloudGenus == 8 ? 1320.0 : (uCloudGenus == 9 ? 1220.0 : 1450.0)));
        return evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uCloudGenus, manualY, 1.0, overcastDim, tSceneCap);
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

vec3 evalMoonAndStars(vec3 rd, vec3 sun, float effDarken, float radPerPx) {
    vec3 outCol = vec3(0.0);
    float clearVis = 1.0 - effDarken * 0.94;
    if (clearVis <= 0.01) return outCol;

    vec3 moonDir = -sun;
    float moonAbove = smoothstep(-0.08, 0.04, moonDir.y) * smoothstep(-0.01, 0.025, rd.y);
    float moonDot = dot(rd, moonDir);
    float moonVis = moonAbove * smoothstep(0.05, 0.65, uNightFactor + uSunsetFactor * 0.35) * clearVis;

    if (moonVis > 0.001 && moonDot > 0.5) {
        float corona = pow(moonDot, 48.0) * 0.20 + pow(moonDot, 220.0) * 0.36;
        outCol += vec3(0.42, 0.56, 0.82) * corona * moonVis;
    }

    float moonRadius = 0.032;
    float cosR = cos(moonRadius);
    float starMask = 1.0;
    if (moonDot > cosR - 0.002 && moonVis > 0.001) {
        vec3 upRef = (abs(moonDir.y) < 0.95) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
        vec3 mRight = normalize(cross(upRef, moonDir));
        vec3 mUp    = cross(moonDir, mRight);
        vec2 mUV = vec2(dot(rd, mRight), dot(rd, mUp)) / moonRadius;
        float r2 = dot(mUV, mUV);
        float disc = 1.0 - smoothstep(0.94, 1.02, sqrt(r2));
        starMask = 1.0 - disc;
        if (r2 < 1.04) {
            float mz = sqrt(max(0.0, 1.0 - min(r2, 1.0)));
            vec3 mNorm = vec3(mUV, mz);

            float phaseAng = float(uMoonPhase) * (2.0 * PI / 8.0);
            vec3 mLight = normalize(vec3(sin(phaseAng), 0.14, cos(phaseAng)));
            float phaseLit = smoothstep(-0.07, 0.14, dot(mNorm, mLight));
            float limb = 0.72 + 0.28 * pow(max(mz, 1e-6), 0.45);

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
    if (starVis > 0.01 && moonDot > 0.5) {
        float m2 = moonDot * moonDot;
        float m4 = m2 * m2;
        float m8 = m4 * m4;
        starVis *= (1.0 - (m8 * m8 * m2) * 0.65);
    }
    if (starVis > 0.01) {
        vec3 p1 = rd * 240.0;
        vec3 id1 = floor(p1);
        vec3 f1 = fract(p1) - 0.5;
        vec3 r1 = starHash33(id1);
        float pxR1 = clamp(radPerPx * 240.0 * 1.15, 0.014, 0.11);
        float d1 = length(f1 - (r1 - 0.5) * 0.65);
        float b1 = (1.0 - smoothstep(pxR1 * 0.16, pxR1, d1)) * step(0.92, r1.x) * pow(max(fract(r1.y * 17.3), 1e-5), 1.8);
        float tw1 = 0.80 + 0.20 * sin(uTime * (1.8 + r1.z * 2.5) + r1.x * 62.8);
        vec3 sCol1 = mix(vec3(0.75, 0.85, 1.0), vec3(1.0, 0.92, 0.78), r1.z);

        float pxR2 = clamp(radPerPx * 420.0 * 1.15, 0.014, 0.09);
        vec3 p2 = rd * 420.0 + vec3(13.7);
        vec3 id2 = floor(p2);
        vec3 f2 = fract(p2) - 0.5;
        vec3 r2 = starHash33(id2);
        float d2 = length(f2 - (r2 - 0.5) * 0.60);
        float b2 = (1.0 - smoothstep(pxR2 * 0.18, pxR2, d2)) * step(0.945, r2.x) * 0.55;

        outCol += (sCol1 * b1 * tw1 + vec3(0.82, 0.88, 1.0) * b2) * starVis * 0.95;
    }

    return outCol;
}

void evalHorizonAndDarken(
    vec3 rd, vec3 sun, float elev, float sunAz,
    out vec3 horizDirCol, out float effDarken, out float stratusAmt
) {
    float hazeAmp = clamp(uHazeDensity > 0.001 ? uHazeDensity : 0.55, 0.0, 1.0);
    float sunHorizAlign = max(sunAz, 0.0);
    float azWrap = clamp(0.5 + 0.5 * sunAz, 0.0, 1.0);

    // Directional solar-side fade applies ONLY to the pink/dusk phase (uDuskFactor); all other phases use original full sky!
    float pinkDirMask = clamp(uDuskFactor * (1.0 - uNightFactor * 0.90), 0.0, 1.0);
    vec3 baseHoriz = uSkyHorizon;
    float warmGlow = (sunHorizAlign > 0.002)
        ? (pow(sunHorizAlign, mix(2.4, 1.25, uSunsetFactor)) * exp(-elev * mix(5.0, 2.4, uSunsetFactor)))
        : 0.0;
    if (pinkDirMask > 0.005) {
        float azSafe = max(azWrap, 1e-5);
        float solarSide = pow(azSafe, 1.15);
        float sb0 = 4.0 * azWrap * (1.0 - azWrap);
        float sb2 = (sb0 * sb0) * (0.57 + 0.43 * sb0);
        vec3 antiHoriz = vec3(0.18, 0.25, 0.44) * mix(1.0, 0.44, uTwilightDark);
        vec3 sideLilac = vec3(0.42, 0.34, 0.52) * mix(1.0, 0.52, uTwilightDark);
        baseHoriz = mix(antiHoriz, uSkyHorizon, mix(1.0, solarSide, pinkDirMask));
        baseHoriz = mix(baseHoriz, sideLilac, sb2 * pinkDirMask * 0.34);
        warmGlow  = mix(warmGlow, pow(azSafe, 2.1) * exp(-elev * 2.8), pinkDirMask);
    }
    if (uSunsetFactor > 0.01 && uNightFactor < 0.99) {
        float invAz = max(1.0 - azWrap, 0.0);
        float sunsetAnti = invAz * sqrt(invAz) * uSunsetFactor * (1.0 - pinkDirMask * 0.60) * (1.0 - uNightFactor);
        baseHoriz = mix(baseHoriz, vec3(0.46, 0.44, 0.60), sunsetAnti * 0.58);
    }

    horizDirCol = mix(
        baseHoriz,
        uSkyHorizonWarm,
        clamp(warmGlow * (0.45 + 0.55 * uSunsetFactor) + uSunsetFactor * 0.22 * azWrap, 0.0, 1.0)
    );
    float dayHumid = (1.0 - uSunsetFactor) * (1.0 - uDuskFactor) * (1.0 - uNightFactor) * (1.0 - max(uStormDarken, uRainMorph)) * hazeAmp;
    if (dayHumid > 0.005) {
        horizDirCol = mix(horizDirCol, vec3(0.84, 0.89, 0.94), dayHumid * 0.26 * exp(-elev * 7.5));
    }

    stratusAmt = (uCloudGenus == 4)
        ? 1.0
        : ((uCloudGenus == 11 && uLowGenus == 4)
            ? ((1.0 - smoothstep(0.12, 0.38, uFrontStrength)) * (1.0 - smoothstep(0.08, 0.32, uRainMorph)))
            : 0.0);
    if (stratusAmt > 0.005) {
        float stTwi = 1.0 - 0.28 * uTwilightDark * (1.0 - uNightFactor * 0.70);
        vec3 mistSky = vec3(0.64, 0.69, 0.75) * (1.0 - uNightFactor * 0.88) * stTwi;
        horizDirCol = mix(horizDirCol, mistSky, 0.65 * stratusAmt);
    }

    float dirAlong = dot(rd.xz, getStormWindDir());
    float skyFrontMask = max(
        smoothstep(-2800.0, 2800.0, uFrontLead - dirAlong * 5000.0) * uFrontStrength,
        uRainMorph
    );
    effDarken = clamp(max(max(uStormDarken, uRainMorph * 0.94), skyFrontMask * mix(0.88, 0.78, uFrontThunder)), 0.0, 1.0);
    if (effDarken > 0.01) {
        float warmTint = max(uSunsetFactor, uDuskFactor) * (1.0 - uNightFactor * 0.90);
        vec3 stormSky = (vec3(0.28, 0.32, 0.40) + vec3(0.055 * warmTint, 0.008 * warmTint, 0.020 * uDuskFactor * (1.0 - uNightFactor * 0.90)))
                      * (1.0 - uNightFactor * 0.88);
        horizDirCol = mix(horizDirCol, stormSky, smoothstep(0.0, 0.78, effDarken));
    }
}

vec4 sampleCloudBufferSmooth(vec2 uv) {
    vec4 center = texture(uCloudBuffer2D, uv);
    float cLuma = dot(center.rgb, vec3(0.299, 0.587, 0.114));
    float gradA = abs(dFdx(center.a)) + abs(dFdy(center.a));
    float gradL = abs(dFdx(cLuma)) + abs(dFdy(cLuma));
    if (center.a > 0.996 || (gradA < 0.008 && gradL < 0.012)) return center;
    vec2 texel = 1.0 / max(vec2(textureSize(uCloudBuffer2D, 0)), vec2(1.0));
    vec4 sum = center * 1.4;
    float wSum = 1.4;
    const vec2 offs[4] = vec2[4](
        vec2(-1.0,  0.0), vec2( 1.0,  0.0), vec2( 0.0, -1.0), vec2( 0.0,  1.0)
    );
    for (int i = 0; i < 4; ++i) {
        vec4 s = texture(uCloudBuffer2D, clamp(uv + offs[i] * texel, vec2(0.001), vec2(0.999)));
        float dA = abs(s.a - center.a);
        float dL = abs(dot(s.rgb, vec3(0.299, 0.587, 0.114)) - cLuma);
        float w = exp(-dA * 20.0 - dL * 3.5);
        sum += s * w;
        wSum += w;
    }
    return sum / wSum;
}

vec3 evalPostRainRainbow(vec3 rd, vec3 sun, float effDarken) {
    float postRain = uTerrainWetness * (1.0 - smoothstep(0.12, 0.75, uRainMorph)) * (1.0 - effDarken * 0.72);
    float sunVis = smoothstep(0.01, 0.14, sun.y) * (1.0 - smoothstep(0.32, 0.68, sun.y)) * (1.0 - uNightFactor * 0.96);
    float strength = postRain * sunVis * smoothstep(0.03, 0.16, rd.y);
    if (strength <= 0.005) return vec3(0.0);

    float antiCos = dot(rd, -sun);
    if (antiCos < 0.56 || antiCos > 0.80) return vec3(0.0);
    float angDeg = acos(clamp(antiCos, -1.0, 1.0)) * (180.0 / PI);

    float pRa = (angDeg - 42.3) / 0.55;
    float pGa = (angDeg - 41.5) / 0.58;
    float pBa = (angDeg - 40.7) / 0.60;
    float pR = exp(-(pRa * pRa));
    float pG = exp(-(pGa * pGa));
    float pB = exp(-(pBa * pBa));
    vec3 primary = vec3(pR * 1.05 + pG * 0.30, pG * 0.95 + pR * 0.22 + pB * 0.15, pB * 1.05 + pR * 0.14);

    float sRa = (angDeg - 50.6) / 0.85;
    float sGa = (angDeg - 51.6) / 0.90;
    float sBa = (angDeg - 52.6) / 0.95;
    float sR = exp(-(sRa * sRa));
    float sG = exp(-(sGa * sGa));
    float sB = exp(-(sBa * sBa));
    vec3 secondary = vec3(sR * 1.0 + sG * 0.25, sG * 0.9 + sR * 0.2, sB * 1.0) * 0.30;

    return (primary + secondary) * uSunColor * (strength * 0.34);
}

void main() {
    vec3 rd = normalize(vRayDir);
    vec3 sun = normalize(uSunDir);

    if (uRenderPass == 0) {
        if (rd.y < -0.16 && uCamPos.y < min(155.0, uMinCloudY)) {
            fragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
        float tSceneCap = 1e9;
        bool isTerrainFg = false;
        if (uHasSceneDepth != 0) {
            vec2 invRes = 1.0 / max(uViewportSize.xy, vec2(1.0));
            vec2 uv = gl_FragCoord.xy * invRes;
            float dC = textureLod(uSceneDepthTex, uv, 0.0).r;
            bool hitFg = false;
            if (dC < 0.9999) {
                vec2 pad = invRes * 1.35;
                float d0 = textureLod(uSceneDepthTex, clamp(uv + vec2(-pad.x, -pad.y), vec2(0.001), vec2(0.999)), 0.0).r;
                float d1 = textureLod(uSceneDepthTex, clamp(uv + vec2( pad.x, -pad.y), vec2(0.001), vec2(0.999)), 0.0).r;
                float d2 = textureLod(uSceneDepthTex, clamp(uv + vec2(-pad.x,  pad.y), vec2(0.001), vec2(0.999)), 0.0).r;
                float d3 = textureLod(uSceneDepthTex, clamp(uv + vec2( pad.x,  pad.y), vec2(0.001), vec2(0.999)), 0.0).r;
                hitFg = (max(max(d0, d1), max(d2, d3)) < 0.9999);
            }
            if (hitFg) {
                if (rd.y <= 0.0 && uCamPos.y < uMinCloudY - 6.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                vec4 clipS = vec4(uv * 2.0 - 1.0, dC * 2.0 - 1.0, 1.0);
                vec4 vS = uInvProj * clipS;
                tSceneCap = length(vS.xyz / ((abs(vS.w) > 1e-5) ? vS.w : 1e-5));
                float endY = uCamPos.y + rd.y * tSceneCap;
                if (uCamPos.y < uMinCloudY - 6.0 && endY < uMinCloudY - 6.0) {
                    fragColor = vec4(0.0, 0.0, 0.0, 1.0);
                    return;
                }
                isTerrainFg = true;
            }
        }

        bool hasValidPrev = false;
        vec2 prevUv = vec2(0.0);
        float motionPx = 0.0;
        if (uHasPrevCloud != 0) {
            vec4 prevClip = uPrevViewProjNoTrans * vec4(rd * 4000.0, 1.0);
            if (prevClip.w > 0.1) {
                prevUv = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
                if (all(greaterThan(prevUv, vec2(0.004))) && all(lessThan(prevUv, vec2(0.996)))) {
                    vec2 curUv = gl_FragCoord.xy / max(uViewportSize.xy, vec2(1.0));
                    motionPx = length((prevUv - curUv) * uViewportSize.xy);
                    hasValidPrev = true;
                }
            }
        }
        float elev0 = clamp(rd.y, 0.0, 1.0);
        vec2 rdH0 = normalize(rd.xz + vec2(1e-5));
        vec2 sunH0 = normalize(sun.xz + vec2(1e-5));
        float sunAz0 = dot(rdH0, sunH0);
        vec3 horizDirCol0;
        float effDarken0;
        float stratusAmt0;
        evalHorizonAndDarken(rd, sun, elev0, sunAz0, horizDirCol0, effDarken0, stratusAmt0);
        vec3 horizLin0 = fastToLinear(horizDirCol0);
        vec4 currCloud = raymarchClouds(uCamPos, rd, sun, horizLin0, effDarken0, tSceneCap);

        if (hasValidPrev && !isTerrainFg) {
            vec4 prevCloud = texture(uCloudBuffer2D, prevUv);
            bool prevWasEmpty = (prevCloud.a > 0.995 && dot(prevCloud.rgb, prevCloud.rgb) < 1e-6);
            if (!(prevWasEmpty && currCloud.a < 0.72)) {
                float diffA = abs(prevCloud.a - currCloud.a);
                float disocc = smoothstep(0.22, 0.62, diffA) * 0.55;
                float minBlend = 0.12;
                float blend = clamp(minBlend + motionPx * 0.14 + disocc, minBlend, 0.88);
                currCloud = mix(prevCloud, currCloud, blend);
            }
        }
        fragColor = currCloud;
        return;
    }

    float radPerPx = max(length(dFdx(rd)), length(dFdy(rd)));
    float elev = clamp(rd.y, 0.0, 1.0);
    vec2 rdH = normalize(rd.xz + vec2(1e-5));
    vec2 sunH = normalize(sun.xz + vec2(1e-5));
    float sunAz = dot(rdH, sunH);
    float sunHorizAlign = max(sunAz, 0.0);
    float antiSunAlign  = max(-sunAz, 0.0);

    vec3 horizDirCol;
    float effDarken;
    float stratusAmt;
    evalHorizonAndDarken(rd, sun, elev, sunAz, horizDirCol, effDarken, stratusAmt);

    // Directional sky fade strictly for the pink/dusk phase (uDuskFactor); Golden & Sunset stay 100% original!
    float pinkDirMask = clamp(uDuskFactor * (1.0 - uNightFactor * 0.90), 0.0, 1.0);
    float azWrap = clamp(0.5 + 0.5 * sunAz, 0.0, 1.0);
    float midSolar = 1.0;
    vec3 effSkyMid = uSkyMid;
    vec3 effSkyZen = uSkyZenith;
    if (pinkDirMask > 0.005) {
        float azSafe = max(azWrap, 1e-5);
        midSolar = pow(azSafe, 1.35);
        float zenSolar = pow(azSafe, 1.65) * 0.55;
        float sb0 = 4.0 * azWrap * (1.0 - azWrap);
        float sb2 = (sb0 * sb0) * (0.57 + 0.43 * sb0);
        vec3 antiMid  = vec3(0.12, 0.18, 0.38) * mix(1.0, 0.44, uTwilightDark);
        vec3 antiZen  = vec3(0.065, 0.10, 0.28) * mix(1.0, 0.40, uTwilightDark);
        vec3 midLilac = vec3(0.32, 0.28, 0.48) * mix(1.0, 0.50, uTwilightDark);
        effSkyMid = mix(antiMid, uSkyMid, mix(1.0, midSolar, pinkDirMask));
        effSkyMid = mix(effSkyMid, midLilac, sb2 * pinkDirMask * 0.30);
        effSkyZen = mix(antiZen, uSkyZenith, mix(1.0, zenSolar, pinkDirMask));
    }
    if (uSunsetFactor > 0.01 && uNightFactor < 0.99) {
        float invAzM = max(1.0 - azWrap, 0.0);
        float sunsetAntiM = invAzM * sqrt(invAzM) * uSunsetFactor * (1.0 - pinkDirMask * 0.60) * (1.0 - uNightFactor);
        effSkyMid = mix(effSkyMid, vec3(0.26, 0.35, 0.58), sunsetAntiM * 0.68);
        effSkyZen = mix(effSkyZen, vec3(0.14, 0.22, 0.46), sunsetAntiM * 0.45);
    }

    vec3 skyCol = mix(horizDirCol, effSkyMid, smoothstep(0.0, 0.38, elev));
    skyCol = mix(skyCol, effSkyZen, smoothstep(0.22, 0.86, elev));
    skyCol = mix(skyCol, mix(effSkyMid * 0.58, horizDirCol * 0.72, 0.5), 1.0 - smoothstep(-0.30, 0.0, rd.y));

    float rainClear = 1.0 - effDarken * 0.94;
    if (uSunsetFactor > 0.01 && rainClear > 0.02) {
        // Exact original Golden & Sunset sky bands
        float solarRibbon = pow(max(sunHorizAlign, 1e-5), 2.2) * exp(-abs(rd.y - 0.02) * 8.5);
        float mArg = (elev - 0.22) / 0.15;
        float vArg = (elev - 0.10) / 0.09;
        float magentaArch = pow(max(sunHorizAlign, 1e-5), 1.1) * exp(-(mArg * mArg));
        float venusBelt   = pow(max(antiSunAlign, 1e-5), 1.6) * exp(-(vArg * vArg));
        float earthShadow = pow(max(antiSunAlign, 1e-5), 1.4) * exp(-elev * 14.0);
        skyCol += vec3(0.95, 0.36, 0.08) * solarRibbon * uSunsetFactor * 0.24 * rainClear;
        skyCol += vec3(0.48, 0.16, 0.34) * magentaArch * uSunsetFactor * 0.14 * rainClear;
        skyCol += vec3(0.58, 0.26, 0.42) * venusBelt   * uSunsetFactor * 0.18 * rainClear;
        skyCol = mix(skyCol, vec3(0.14, 0.18, 0.34), earthShadow * uSunsetFactor * 0.40);
    }
    if (uDuskFactor > 0.01 && rainClear > 0.02) {
        // Directional photographic coral-rose pink afterglow on setting-sun side only
        float pArg = (elev - 0.11) / 0.18;
        float pinkBelt   = exp(-(pArg * pArg));
        float violetDome = smoothstep(0.10, 0.62, elev);
        float solarRose  = azWrap * azWrap;
        float antiShadow = pow(max(1.0 - azWrap, 1e-5), 2.2) * exp(-elev * 10.0);
        skyCol += vec3(0.62, 0.34, 0.42) * pinkBelt * solarRose * uDuskFactor * 0.15 * rainClear;
        skyCol += vec3(0.20, 0.15, 0.32) * violetDome * (0.25 + 0.75 * midSolar) * uDuskFactor * 0.08 * rainClear;
        skyCol = mix(skyCol, vec3(0.08, 0.11, 0.24), antiShadow * uDuskFactor * 0.34);
    }

    float twilightBand = smoothstep(-0.22, -0.02, sun.y) * (1.0 - smoothstep(-0.02, 0.10, sun.y));
    if (twilightBand > 0.005 && rainClear > 0.02) {
        skyCol += vec3(0.52, 0.24, 0.16) * twilightBand * exp(-abs(rd.y) * 9.0) * 0.20 * rainClear * (1.0 - uDuskFactor * 0.65);
    }

    if (stratusAmt > 0.005) {
        float stTwi = 1.0 - 0.28 * uTwilightDark * (1.0 - uNightFactor * 0.70);
        vec3 mistSky = vec3(0.64, 0.69, 0.75) * (1.0 - uNightFactor * 0.88) * stTwi;
        skyCol = mix(skyCol, mistSky, 0.65 * stratusAmt * smoothstep(0.0, 0.38, elev));
    }

    if (effDarken > 0.01) {
        float warmTint = max(uSunsetFactor, uDuskFactor) * (1.0 - uNightFactor * 0.90);
        vec3 stormSky = (vec3(0.28, 0.32, 0.40) + vec3(0.055 * warmTint, 0.008 * warmTint, 0.020 * uDuskFactor * (1.0 - uNightFactor * 0.90)))
                      * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, smoothstep(0.0, 0.78, effDarken));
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

    float stratusSunDim = mix(1.0, 0.35, stratusAmt);
    float sunAbove = smoothstep(-0.10, 0.03, sun.y) * (1.0 - effDarken * 0.88) * stratusSunDim;
    float discVis = smoothstep(-0.022, 0.012, sun.y) * smoothstep(-0.008, 0.018, rd.y) * (1.0 - effDarken * 0.92) * mix(1.0, 0.20, stratusAmt);
    float mieGlow = sd9 * (0.10 + 0.24 * uSunsetFactor) * sunAbove
                  + sd64 * (0.18 + 0.22 * uSunsetFactor) * sunAbove;
    float discCore = smoothstep(0.99968, 0.99988, sunDot) * discVis;
    float discHalo = smoothstep(0.99920, 0.99972, sunDot) * discVis;
    vec3 sunDiscCol = mix(uSunColor, vec3(1.0, 0.96, 0.86), discCore * 0.85) * (discHalo * 0.55 + discCore * 0.95);

    skyCol += (uSunColor * mieGlow + sunDiscCol) * (1.0 - uNightFactor * 0.94);
    skyCol += evalMoonAndStars(rd, sun, max(effDarken, stratusAmt * 0.72), radPerPx);
    skyCol += evalPostRainRainbow(rd, sun, effDarken);

    if (uTwilightDark > 0.01) {
        float upperMask = mix(0.28, 1.0, smoothstep(0.04, 0.52, elev));
        skyCol *= mix(1.0, 0.80, uTwilightDark * (1.0 - uNightFactor * 0.85) * upperMask);
    }
    vec3 skyLin = pow(max(skyCol, vec3(1e-6)), vec3(2.2));
    vec4 clouds;
    if (uRenderPass == 1) {
        vec2 screenUV = clamp(gl_FragCoord.xy / max(uViewportSize.xy, vec2(1.0)), vec2(0.001), vec2(0.999));
        clouds = sampleCloudBufferSmooth(screenUV);
    } else {
        vec3 horizLin = fastToLinear(horizDirCol);
        clouds = raymarchClouds(uCamPos, rd, sun, horizLin, effDarken, 1e9);
    }

    vec3 hdrCol = skyLin * clouds.a + clouds.rgb;
    vec3 mapped = acesFilm(hdrCol * mix(0.94, 1.04, uNightFactor));
    fragColor = vec4(fastToSrgb(mapped), 1.0);
}