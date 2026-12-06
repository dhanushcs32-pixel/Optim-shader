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
uniform float uNightFactor;
uniform float uHazeDensity;

uniform vec3 uCamPos;
uniform vec3 uSunLin;
uniform vec3 uAmbientLin;
uniform float uCloudAltLow;
uniform float uCloudThick;
uniform float uCloudCoverage;
uniform float uCloudDensity;
uniform vec3 uCloudWind;
uniform int uCloudGenus;
uniform float uTime;

uniform vec3 uCloudScaleMeters;
uniform float uCloudDensityMult;
uniform float uCloudCellSize;

uniform sampler2D uCloudWeatherMap;
uniform sampler3D uCloudBase3D;
uniform sampler3D uCloudDetail3D;
uniform sampler3D uCumulusHero3D;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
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

const float PLANET_R = 45000.0;
const float PI = 3.14159265;

vec3 acesFilm(vec3 x) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}

float remap(float v, float lo, float hi) {
    return clamp((v - lo) / max(hi - lo, 1e-4), 0.0, 1.0);
}

// Normalized Henyey-Greenstein phase (isotropic = 1.0, avoids 1/(4*PI) darkening)
float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4);
    return (1.0 - g2) / (denom * sqrt(denom));
}

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

vec2 hash22(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// Exact ray-sphere intersection centered beneath the camera at (0, -PLANET_R, 0)
vec2 intersectPlanetShell(float camY, vec3 rd, float radius) {
    vec3 oc = vec3(0.0, camY + PLANET_R, 0.0);
    float b = dot(oc, rd);
    float c = dot(oc, oc) - radius * radius;
    float h = b * b - c;
    if (h < 0.0) return vec2(-1.0);
    h = sqrt(h);
    return vec2(-b - h, -b + h);
}

// 4-octave normalized multi-scattering: keeps sunlit clouds luminous white
// with soft internal scattering and silver linings
float multiScatterDirect(float sunOD, float cosTheta) {
    float p0 = mix(hgPhase(cosTheta, 0.78), hgPhase(cosTheta, -0.22), 0.25);
    float p1 = mix(hgPhase(cosTheta, 0.42), 1.0, 0.40);
    float p2 = mix(hgPhase(cosTheta, 0.16), 1.0, 0.72);
    float p3 = 1.0;

    return 0.48 * p0 * exp(-sunOD * 1.00)
         + 0.34 * p1 * exp(-sunOD * 0.38)
         + 0.24 * p2 * exp(-sunOD * 0.14)
         + 0.18 * p3 * exp(-sunOD * 0.045);
}

// ============================================================================
// HERO VDB VOLUME RAYMARCHER (JangaFX CC0 Cumulus 128^3)
// Front-to-back 2D DDA grid traversal for accurate sorting & horizon fill
// ============================================================================
vec3 cumulusHash32(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yzz) * p3.zyx);
}

vec2 cumulusRayAABB(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax) {
    vec3 safeRd = vec3(
        abs(rd.x) > 1e-6 ? rd.x : (rd.x >= 0.0 ? 1e-6 : -1e-6),
        abs(rd.y) > 1e-6 ? rd.y : (rd.y >= 0.0 ? 1e-6 : -1e-6),
        abs(rd.z) > 1e-6 ? rd.z : (rd.z >= 0.0 ? 1e-6 : -1e-6)
    );
    vec3 invRd = 1.0 / safeRd;
    vec3 t0 = (bmin - ro) * invRd;
    vec3 t1 = (bmax - ro) * invRd;
    vec3 tsmall = min(t0, t1);
    vec3 tbig   = max(t0, t1);
    float tEnter = max(max(tsmall.x, tsmall.y), max(tsmall.z, 0.0));
    float tExit  = min(min(tbig.x,   tbig.y),   tbig.z);
    return vec2(tEnter, tExit);
}

float cumulusHG(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4);
    return (1.0 - g2) / (4.0 * PI * denom * sqrt(denom));
}

float cumulusMultiScatter(float opticalDepth, float cosTheta) {
    const float a = 0.42;
    const float b = 0.45;
    const float c = 0.50;
    const float g0 = 0.72;
    const float normW = 1.0 / (1.0 + a + a * a + a * a * a);

    float acc = 0.0;
    float an = 1.0;
    float bn = 1.0;
    float cn = 1.0;
    for (int n = 0; n < 4; ++n) {
        float phase = 0.75 * cumulusHG(cosTheta, g0 * cn)
                    + 0.25 * cumulusHG(cosTheta, -0.25 * cn);
        acc += (an * normW) * exp(-opticalDepth * bn) * phase;
        an *= a;
        bn *= b;
        cn *= c;
    }
    return acc;
}

float cumulusSampleCell(vec3 localPos, vec3 invHalfScale, mat2 rotXZ, vec2 mirrorXZ, vec3 warpOff, vec4 chanMask, bool doDetail) {
    vec2 rXZ = (rotXZ * localPos.xz) * mirrorXZ;
    vec3 uvw = vec3(
        rXZ.x * invHalfScale.x * 0.5 + 0.5,
        localPos.y * invHalfScale.y * 0.5,
        rXZ.y * invHalfScale.z * 0.5 + 0.5
    );
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) {
        return 0.0;
    }
    float d = dot(texture(uCumulusHero3D, uvw), chanMask);
    if (doDetail && d > 0.005) {
        // Subtle per-cell 3D Worley edge erosion breaks up identical silhouettes while keeping 0 borders intact
        float det = texture(uCloudDetail3D, uvw * 2.6 + warpOff).r;
        d = clamp(d - (1.0 - det) * 0.13 * (1.0 - d), 0.0, 1.0);
    }
    return d;
}

vec4 renderCumulusHeroLayer(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, int genus, float baseY, float coverage) {
    float maxLayerH = (genus == 2) ? (410.0 * 1.25)
                    : (genus == 1) ? (350.0 * 1.32)
                    : (genus == 4) ? (140.0 * 1.32)
                    : (uCloudScaleMeters.y * 1.34);
    float topY  = baseY + maxLayerH;

    if (ro.y < baseY && rd.y <= 0.004) return vec4(0.0, 0.0, 0.0, 1.0);
    if (ro.y > topY  && rd.y >= -0.004) return vec4(0.0, 0.0, 0.0, 1.0);

    float safeRy = abs(rd.y) > 1e-5 ? rd.y : (rd.y >= 0.0 ? 1e-5 : -1e-5);
    float tSlab0 = (baseY - ro.y) / safeRy;
    float tSlab1 = (topY  - ro.y) / safeRy;
    float tLayerEnter = max(min(tSlab0, tSlab1), 0.0);
    float maxFarDist  = (genus == 2) ? 10500.0 : (genus == 1 ? 8500.0 : 6800.0);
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

    float jitter = ignHash(gl_FragCoord.xy);
    float cosTheta = dot(rd, sunDir);
    float sunVis = smoothstep(-0.08, 0.05, sunDir.y) * (1.0 - uNightFactor * 0.92);
    // Physically calibrated linear moonlight (prevents glowing outlines after sRGB gamma)
    vec3 moonDir = -sunDir;
    float cosMoon = dot(rd, moonDir);
    float moonVis = smoothstep(0.02, 0.25, moonDir.y) * uNightFactor;
    vec3 moonRad = vec3(0.055, 0.075, 0.120) * moonVis;

    float stormMood = (genus == 2) ? 0.84 : 1.0;
    vec3 sunRadiance  = uSunLin * 1.48 * stormMood * sunVis;
    vec3 nightAmb = vec3(0.014, 0.022, 0.042) * uNightFactor;
    vec3 skyZenithCol = mix(uAmbientLin * 0.82, vec3(0.68, 0.80, 0.96), 0.24) * stormMood * (1.0 - uNightFactor * 0.82) + nightAmb * 1.6;
    vec3 skyUnderCol  = mix(uAmbientLin * 0.18, horizonLin * 0.26, 0.24) * (genus == 2 ? 0.65 : 1.0) * (1.0 - uNightFactor * 0.85) + nightAmb * 0.7;

    const float sunFrac[6] = float[6](0.025, 0.06, 0.12, 0.22, 0.38, 0.65);
    // Verified per-channel scales & density multipliers across all 4 isolated VDB packs
    const vec3 CUMULUS_SCALES[4] = vec3[4](
        vec3(289.75, 151.52, 420.0), // R: cloud_02 (wide balanced)
        vec3(219.61, 108.47, 310.0), // G: cloud_05 (compact dome)
        vec3(237.09, 151.19, 390.0), // B: cloud_09 (twin-turret)
        vec3(258.75, 140.16, 460.0)  // A: cloud_10 (elongated bank)
    );
    const float CUMULUS_DENS[4] = float[4](0.16, 0.17, 0.16, 0.15);

    const vec3 CONGESTUS_SCALES[4] = vec3[4](
        vec3(357.66, 340.0, 526.04), // R: cloud_03 (single-column tower)
        vec3(278.07, 310.0, 537.61), // G: cloud_01 (twin-turret tower)
        vec3(289.24, 350.0, 528.65), // B: cloud_08 (massive congestus)
        vec3(355.76, 290.0, 533.07)  // A: cloud_04 (wind-sheared turret)
    );
    const float CONGESTUS_DENS[4] = float[4](0.13, 0.13, 0.125, 0.135);

    const vec3 CB_SCALES[4] = vec3[4](
        vec3(560.0, 390.0, 660.0), // R: wide_anvil
        vec3(500.0, 370.0, 680.0), // G: sheared_anvil
        vec3(580.0, 410.0, 620.0), // B: flared_tower
        vec3(520.0, 400.0, 640.0)  // A: multi_lobe_storm
    );
    const float CB_DENS[4] = float[4](0.14, 0.14, 0.135, 0.14);

    const vec3 SC_SCALES[4] = vec3[4](
        vec3(640.0, 125.0, 560.0), // R: rolling_bank
        vec3(660.0, 105.0, 580.0), // G: patchy_gaps
        vec3(720.0, 115.0, 380.0), // B: wind_roll_street
        vec3(620.0, 140.0, 580.0)  // A: heavy_prefrontal
    );
    const float SC_DENS[4] = float[4](0.145, 0.135, 0.14, 0.165);

    const vec4 VAR_MASKS[4] = vec4[4](
        vec4(1.0, 0.0, 0.0, 0.0),
        vec4(0.0, 1.0, 0.0, 0.0),
        vec4(0.0, 0.0, 1.0, 0.0),
        vec4(0.0, 0.0, 0.0, 1.0)
    );

    vec3 totalScat = vec3(0.0);
    float totalT = 1.0;

    // Walk up to 18 cells front-to-back so diagonal horizon rays never clip early
    for (int cStep = 0; cStep < 18; ++cStep) {
        if (totalT < 0.015) break;

        vec3 rnd = cumulusHash32(cell);
        float spawnCov = (genus == 4) ? clamp(coverage + 0.18, 0.0, 0.96) : coverage;
        if (rnd.x <= spawnCov) {
            float angle = rnd.y * 6.28318530718;
            mat2 rotXZ = mat2(cos(angle), -sin(angle), sin(angle), cos(angle));

            vec3 rnd2 = cumulusHash32(cell + 17.3);
            vec2 mirrorXZ = vec2(rnd2.z > 0.5 ? 1.0 : -1.0, fract(rnd.x * 31.7) > 0.5 ? 1.0 : -1.0);
            vec3 warpOff = vec3(rnd.z, rnd2.x, rnd2.y);

            // Uniform 0..3 variant selection independent of uCloudCoverage
            int varIdx = int(floor(fract(rnd2.x * 11.3 + rnd2.y * 23.7 + rnd.z * 7.1) * 4.0)) & 3;
            vec4 chanMask = VAR_MASKS[varIdx];
            float baseDens;
            vec3 baseScale;
            if (genus == 1) {
                baseDens = CONGESTUS_DENS[varIdx]; baseScale = CONGESTUS_SCALES[varIdx];
            } else if (genus == 2) {
                baseDens = CB_DENS[varIdx]; baseScale = CB_SCALES[varIdx];
            } else if (genus == 4) {
                baseDens = SC_DENS[varIdx]; baseScale = SC_SCALES[varIdx];
            } else {
                baseDens = CUMULUS_DENS[varIdx]; baseScale = CUMULUS_SCALES[varIdx];
            }
            float cellDensMult = uCloudDensityMult * (baseDens / 0.16);

            // Non-uniform 3D stretching creates flatter, wider, and taller variations per cell
            vec3 scaleJitter = vec3(
                mix(0.76, 1.24, rnd.z),
                mix(0.72, 1.30, rnd2.x),
                mix(0.76, 1.24, rnd2.y)
            );
            vec3 cloudScale = baseScale * scaleJitter;
            vec3 invHalf = 2.0 / cloudScale;

            // Strictly bound cloud + jitter inside its DDA cell (eliminates grazing boundary clips)
            float rHoriz = 0.5 * length(cloudScale.xz);
            float maxShift = max(0.0, cellSize * 0.48 - rHoriz);
            vec2 cellJitterXZ = (rnd2.xy - 0.5) * (2.0 * maxShift);
            vec3 cellOrigin = vec3(
                (cell.x + 0.5) * cellSize + cellJitterXZ.x + uCloudWind.x,
                baseY,
                (cell.y + 0.5) * cellSize + cellJitterXZ.y + uCloudWind.z
            );

            vec3 bmin = vec3(cellOrigin.x - rHoriz, cellOrigin.y, cellOrigin.z - rHoriz);
            vec3 bmax = vec3(cellOrigin.x + rHoriz, cellOrigin.y + cloudScale.y, cellOrigin.z + rHoriz);

            vec2 hit = cumulusRayAABB(ro, rd, bmin, bmax);
            if (hit.x < hit.y && hit.x < tLayerExit) {
                float tStart = max(hit.x, tLayerEnter);
                float tEnd   = min(hit.y, tLayerExit);
                float span   = tEnd - tStart;
                // Fixed step count removes integer step-popping when panning the camera
                const int steps = 64;
                float ds = span / float(steps);
                float sunBase = 0.42 * length(cloudScale);

                vec3 cloudScat = vec3(0.0);
                float cloudT = 1.0;

                for (int i = 0; i < steps; ++i) {
                    if (cloudT < 0.015) break;

                    float t = tStart + (float(i) + 0.5 * jitter) * ds;
                    vec3 localP = (ro + rd * t) - cellOrigin;
                    float nearFade = smoothstep(0.0, 24.0, t);
                    float d = cumulusSampleCell(localP, invHalf, rotXZ, mirrorXZ, warpOff, chanMask, true) * nearFade;
                    float sigmaT = d * cellDensMult;
                    if (sigmaT <= 1e-4) continue;

                    float od = 0.0;
                    float prevDist = 0.0;
                    for (int s = 0; s < 6; ++s) {
                        float sDist = sunFrac[s] * sunBase;
                        float midDist = 0.5 * (prevDist + sDist);
                        float stepW = sDist - prevDist;
                        prevDist = sDist;
                        vec3 sp = localP + sunDir * midDist;
                        od += cumulusSampleCell(sp, invHalf, rotXZ, mirrorXZ, warpOff, chanMask, false) * cellDensMult * stepW;
                    }

                    // Stronger optical-depth contrast preserves cauliflower bump shadows
                    float ms = cumulusMultiScatter(od * 1.32, cosTheta);
                    float silverBoost = 1.0 + 0.28 * pow(max(cosTheta, 0.0), 6.0) * exp(-od * 0.85);
                    float moonPhase = 0.65 + 0.35 * hgPhase(cosMoon, 0.45);
                    vec3 direct = sunRadiance * (ms * 4.0 * PI) * silverBoost + moonRad * moonPhase * exp(-od * 0.55);
                    float hFrac = clamp(localP.y / cloudScale.y, 0.0, 1.0);
                    vec3 ambient = mix(skyUnderCol, skyZenithCol, pow(hFrac, 0.72))
                                 * (0.22 + 0.78 * exp(-od * 0.65));

                    vec3 lum = (direct + ambient) * sigmaT;
                    float stepT = exp(-sigmaT * ds);
                    vec3 scatStep = (lum - lum * stepT) / max(sigmaT, 1e-5);

                    cloudScat += cloudT * scatStep;
                    cloudT *= stepT;
                }

                // Smooth distance dissolve + far horizon fade so clouds never pop at tLayerExit
                float farFade = smoothstep(maxFarDist - 100.0, maxFarDist - 1900.0, tStart);
                float cloudOpacity = (1.0 - cloudT) * farFade;
                cloudT = 1.0 - cloudOpacity;
                float aerialK = (genus == 2) ? 0.00015 : (genus == 1 ? 0.00020 : 0.00028);
                float aerial = exp(-tStart * aerialK);
                vec3 blendedCloud = mix(horizonLin * cloudOpacity, cloudScat * farFade, aerial);
                totalScat += totalT * blendedCloud;
                totalT *= cloudT;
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
// SEAMLESS 3D OVERCAST VDB RAYMARCHER (Genus 5: Stratus, Genus 6: Nimbostratus)
// ============================================================================
float sampleOvercastVdb(vec3 p, float yLow, float thick, bool isNimbo) {
    float h = (p.y - yLow) / max(thick, 1.0);
    if (h <= 0.0 || h >= 1.0) return 0.0;

    float tile = isNimbo ? 1150.0 : 980.0;
    vec2 uvXZ = (p.xz + uCloudWind.xz * 0.45) / tile;
    vec4 s = texture(uCumulusHero3D, vec3(uvXZ.x, h, uvXZ.y));
    // Blend the 2 variants per genus using a slow macro drift
    float blend = 0.5 + 0.5 * sin(uvXZ.x * 1.7 + uvXZ.y * 1.3);
    float d = isNimbo ? mix(s.b, s.a, blend) : mix(s.r, s.g, blend);
    if (isNimbo && d > 0.01) {
        // Carve turbulent dark storm underbelly texture so Nimbostratus never looks like a flat grey sheet
        float det = texture(uCloudDetail3D, vec3(uvXZ.x * 3.8, h * 2.2, uvXZ.y * 3.8)).r;
        d = clamp(d * mix(0.65, 1.28, det), 0.0, 1.0);
    }
    return d;
}

vec4 renderOvercastVdbLayer(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin, bool isNimbo, float yLow, float deckCov) {
    float thick = isNimbo ? 220.0 : 100.0;
    float yHigh = yLow + thick;

    if (ro.y < yLow && rd.y <= 0.005) return vec4(0.0, 0.0, 0.0, 1.0);
    if (ro.y > yHigh && rd.y >= -0.005) return vec4(0.0, 0.0, 0.0, 1.0);

    float safeRy = abs(rd.y) > 1e-5 ? rd.y : (rd.y >= 0.0 ? 1e-5 : -1e-5);
    float t0 = (yLow  - ro.y) / safeRy;
    float t1 = (yHigh - ro.y) / safeRy;
    float tNear = max(min(t0, t1), 0.0);
    float tFar  = min(max(t0, t1), 5200.0);
    if (tFar <= tNear) return vec4(0.0, 0.0, 0.0, 1.0);

    const int STEPS = 48;
    float ds = (tFar - tNear) / float(STEPS);
    float jitter = ignHash(gl_FragCoord.xy);
    float cosTheta = dot(rd, sunDir);
    float sunVis = smoothstep(-0.08, 0.05, sunDir.y) * (1.0 - uNightFactor * 0.92);

    float baseDens = (isNimbo ? 0.125 : 0.053) * (uCloudDensityMult / 0.16) * clamp(deckCov, 0.08, 1.0);
    float mood = isNimbo ? 0.58 : 0.92;
    vec3 stormHoriz = isNimbo ? mix(horizonLin, vec3(0.14, 0.17, 0.22) * (1.0 - uNightFactor * 0.85), 0.72) : horizonLin;
    vec3 nightAmb = vec3(0.012, 0.018, 0.035) * uNightFactor;
    vec3 sunRad = uSunLin * 1.35 * mood * sunVis;
    vec3 skyTop = mix(uAmbientLin * 0.80, vec3(0.76, 0.82, 0.90), 0.30) * mood * (1.0 - uNightFactor * 0.82) + nightAmb * 1.4;
    vec3 skyBot = mix(uAmbientLin * 0.22, stormHoriz * 0.42, 0.40) * (isNimbo ? 0.55 : 0.85) * (1.0 - uNightFactor * 0.84) + nightAmb * 0.7;

    const float sunFrac[5] = float[5](0.06, 0.16, 0.32, 0.55, 0.85);
    vec3 accum = vec3(0.0);
    float trans = 1.0;

    for (int i = 0; i < STEPS; ++i) {
        if (trans < 0.015) break;
        float t = tNear + (float(i) + 0.5 * jitter) * ds;
        vec3 p = ro + rd * t;
        float d = sampleOvercastVdb(p, yLow, thick, isNimbo) * smoothstep(0.0, 24.0, t);
        float sigmaT = d * baseDens;
        if (sigmaT <= 1e-4) continue;

        float od = 0.0;
        float prevD = 0.0;
        for (int s = 0; s < 5; ++s) {
            float sd = sunFrac[s] * thick * 1.15;
            float mid = 0.5 * (prevD + sd);
            float w = sd - prevD;
            prevD = sd;
            od += sampleOvercastVdb(p + sunDir * mid, yLow, thick, isNimbo) * baseDens * w;
        }

        float ms = cumulusMultiScatter(od * 1.15, cosTheta);
        vec3 direct = sunRad * (ms * 4.0 * PI);
        float hFrac = clamp((p.y - yLow) / thick, 0.0, 1.0);
        vec3 ambient = mix(skyBot, skyTop, pow(hFrac, 0.8)) * (0.28 + 0.72 * exp(-od * 0.55));

        vec3 lum = (direct + ambient) * sigmaT;
        float stepT = exp(-sigmaT * ds);
        accum += trans * ((lum - lum * stepT) / max(sigmaT, 1e-5));
        trans *= stepT;
    }

    float aerial = exp(-tNear * 0.00032);
    vec3 finalCol = mix(stormHoriz * (1.0 - trans), accum, aerial);
    return vec4(finalCol, trans);
}

// ============================================================================
// LAYER A: 3D SDF Hero Sculptures (Congestus, Cumulonimbus Anvil, Lenticular)
// ============================================================================
float sampleHeroSDF(vec3 p, float yLow, float yHigh, bool doDetail) {
    float thick = max(yHigh - yLow, 1.0);
    float h = (p.y - yLow) / thick;
    if (h <= 0.0 || h >= 1.0) return 0.0;

    float cellSize = (uCloudGenus == 2) ? 1450.0 : (uCloudGenus == 3 ? 1150.0 : 920.0);
    vec2 driftXZ = p.xz + uCloudWind.xz * 0.35;
    vec2 cellId = floor(driftXZ / cellSize);
    vec2 rnd = hash22(cellId);
    vec2 rnd2 = hash22(cellId + vec2(37.2, 91.7));

    // Spawn probability controlled by coverage slider
    if (rnd2.x > clamp(uCloudCoverage * 1.15 + 0.18, 0.15, 0.95)) return 0.0;

    vec2 jitter = (rnd - 0.5) * (cellSize * 0.32);
    vec2 localXZ = (fract(driftXZ / cellSize) - 0.5) * cellSize - jitter;
    float sc = mix(0.75, 1.18, rnd2.y);

    float field = 0.0;
    if (uCloudGenus == 1) {
        // CUMULUS CONGESTUS: flat base + stacked asymmetrical cauliflower turret lobes
        float baseR = 230.0 * sc;
        float taperR = mix(baseR, 95.0 * sc, smoothstep(0.08, 0.95, h));
        float rMain = length(localXZ);
        float mainCol = (1.0 - rMain / taperR) * smoothstep(0.0, 0.09, h) * smoothstep(1.0, 0.72, h);

        // Secondary offset billowing lobes for sculptural cauliflower silhouette
        vec2 lobe1Off = vec2(65.0, -45.0) * sc;
        vec2 lobe2Off = vec2(-58.0, 52.0) * sc;
        float l1 = (1.0 - length(vec3((localXZ - lobe1Off) / (135.0 * sc), (h - 0.42) / 0.38)));
        float l2 = (1.0 - length(vec3((localXZ - lobe2Off) / (115.0 * sc), (h - 0.64) / 0.32)));
        float crown = (1.0 - length(vec3(localXZ / (105.0 * sc), (h - 0.80) / 0.24)));
        field = max(max(mainCol, max(l1, l2)), crown);
    } else if (uCloudGenus == 2) {
        // CUMULONIMBUS: wide storm base + central updraft column + flat flared anvil top
        float trunkR = mix(290.0, 155.0, smoothstep(0.04, 0.30, h));
        float anvilBand = smoothstep(0.62, 0.84, h) * smoothstep(1.0, 0.91, h);
        float targetR = mix(trunkR, 480.0, anvilBand) * sc;

        // Shear the anvil slightly downwind like a real supercell
        vec2 windDir = normalize(uCloudWind.xz + vec2(0.8, 0.2));
        vec2 anvilOff = windDir * (anvilBand * 120.0 * sc);
        float rr = length(localXZ - anvilOff);
        float profile = 1.0 - rr / max(targetR, 1.0);
        float vCap = smoothstep(0.0, 0.06, h) * smoothstep(1.0, 0.92, h);
        field = profile * vCap;
    } else {
        // LENTICULAR: 4 stacked silky-smooth saucer ellipsoids (almost no noise)
        float yLoc = p.y - yLow;
        float lens = -1.0;
        for (int k = 0; k < 4; k++) {
            float fk = float(k);
            float cy = thick * (0.18 + fk * 0.21);
            float rx = (260.0 - fk * 36.0) * sc;
            float rz = rx * mix(0.72, 0.95, rnd.x);
            float ry = (22.0 - fk * 2.5) * sc;
            vec2 off = vec2(sin(fk * 1.4 + rnd.x * 6.0), cos(fk * 1.1 + rnd.y * 6.0)) * (16.0 * sc);
            vec3 d = vec3((localXZ.x - off.x) / rx, (yLoc - cy) / ry, (localXZ.y - off.y) / rz);
            lens = max(lens, 1.0 - length(d));
        }
        // Smooth silky saucer profile
        float smoothWarp = (texture(uCloudBase3D, p * 0.0012).r - 0.5) * 0.10;
        float dens = smoothstep(0.0, 0.32, lens + smoothWarp);
        return dens * uCloudDensity * 1.35;
    }

    if (field <= -0.18) return 0.0;

    // Billowy 3D Perlin-Worley displacement sculpts the SDF into cauliflower puffs
    float baseN = texture(uCloudBase3D, (p + uCloudWind * 0.5) * 0.0022).r;
    float anvilSmooth = (uCloudGenus == 2) ? smoothstep(0.68, 0.88, h) : 0.0;
    float dispAmt = mix(0.42, 0.16, anvilSmooth);
    float d = smoothstep(0.0, 0.45, field + (baseN - 0.42) * dispAmt);
    if (d <= 0.001) return 0.0;

    if (doDetail) {
        float det1 = texture(uCloudDetail3D, (p + uCloudWind * 0.8) * 0.0075).r;
        float det2 = texture(uCloudDetail3D, (p + uCloudWind * 1.1) * 0.0185).r;
        float billow = det1 * 0.65 + det2 * 0.35;
        float erode = mix(0.14, 0.44, 1.0 - d) * mix(1.0, 0.35, anvilSmooth);
        d = remap(d, (1.0 - billow) * erode, 1.0);
    }
    return d * uCloudDensity * 1.25;
}

// ============================================================================
// LAYER B: Volumetric Low Cloud Decks (Cumulus, Stratocumulus, Stratus, Nimbo)
// ============================================================================
float sampleDeckDensity(vec3 p, float heightFrac, bool doDetail) {
    if (heightFrac <= 0.0 || heightFrac >= 1.0) return 0.0;

    float wScale = (uCloudGenus == 4) ? 0.00038 : (uCloudGenus == 5 || uCloudGenus == 6 ? 0.00022 : 0.00032);
    vec2 windXZ = uCloudWind.xz * 0.30;
    vec4 w1 = texture(uCloudWeatherMap, (p.xz + windXZ) * wScale);
    vec2 rotXZ = mat2(0.8, -0.6, 0.6, 0.8) * p.xz;
    vec4 w2 = texture(uCloudWeatherMap, (rotXZ + windXZ * 1.25) * (wScale * 2.1));

    float macro = w1.a * 0.65 + w2.r * 0.35;
    float heightVar = clamp(w1.r * 0.65 + w2.g * 0.35, 0.0, 1.0);

    float maxH = (uCloudGenus == 0) ? mix(0.42, 0.98, heightVar) : mix(0.65, 0.96, heightVar);
    if (heightFrac > maxH) return 0.0;
    float hNorm = heightFrac / maxH;

    // Flat condensation base + puffy rounded top
    float hGrad = smoothstep(0.0, 0.12, hNorm) * smoothstep(1.0, 0.38, hNorm);
    if (hGrad < 0.001) return 0.0;

    float covBase = uCloudCoverage;
    if (uCloudGenus == 4) covBase = clamp(uCloudCoverage + 0.18, 0.0, 0.95);      // Stratocumulus
    else if (uCloudGenus == 5) covBase = clamp(uCloudCoverage + 0.36, 0.55, 0.98); // Stratus
    else if (uCloudGenus == 6) covBase = clamp(uCloudCoverage + 0.42, 0.68, 0.99); // Nimbostratus

    float cov = clamp(covBase + (macro - 0.5) * (uCloudGenus == 5 ? 0.30 : 0.68), 0.0, 1.0);
    if (cov <= 0.02) return 0.0;

    vec3 bScale = (uCloudGenus == 5) ? vec3(0.0012, 0.0035, 0.0012) : vec3(0.0024, 0.0046, 0.0024);
    float baseN = texture(uCloudBase3D, (p + uCloudWind * 0.7) * bScale).r;
    float d = remap(baseN * hGrad, 1.0 - cov * 0.86, 1.0);
    if (d <= 0.001) return 0.0;

    if (doDetail && uCloudGenus != 5) {
        vec3 curl = vec3(w1.g - 0.5, 0.0, w1.b - 0.5) * 18.0;
        float det1 = texture(uCloudDetail3D, (p + curl + uCloudWind) * 0.0072).r;
        float det2 = texture(uCloudDetail3D, (p + curl + uCloudWind * 1.2) * 0.0175).r;
        float billow = det1 * 0.65 + det2 * 0.35;
        float carve = mix(billow, 1.0 - billow, smoothstep(0.08, 0.45, hNorm));
        d = remap(d, carve * mix(0.14, 0.46, 1.0 - d), 1.0);
    }

    float densMult = (uCloudGenus == 5) ? 0.55 : (uCloudGenus == 6 ? 1.35 : 1.0);
    return d * mix(0.55, 1.25, smoothstep(0.0, 0.30, hNorm)) * uCloudDensity * densMult;
}

float sampleCloudDensity(vec3 p, float heightFrac, float yLow, float yHigh, bool doDetail) {
    if (uCloudGenus >= 1 && uCloudGenus <= 3) {
        return sampleHeroSDF(p, yLow, yHigh, doDetail);
    }
    return sampleDeckDensity(p, heightFrac, doDetail);
}

float marchSunOpticalDepth(vec3 p, vec3 ro, vec3 sunDir, float yLow, float yHigh) {
    float stepLen = 9.0;
    float od = 0.0;
    float dist = 0.0;
    for (int i = 0; i < 5; i++) {
        dist += stepLen;
        vec3 sp = p + sunDir * dist;
        vec3 rel = vec3(sp.x - ro.x, sp.y + PLANET_R, sp.z - ro.z);
        float alt = length(rel) - PLANET_R;
        float hf = (alt - yLow) / max(yHigh - yLow, 1.0);
        if (hf > 0.0 && hf < 1.0) {
            od += sampleCloudDensity(sp, hf, yLow, yHigh, i < 2) * stepLen;
        }
        stepLen *= 1.65;
    }
    return od;
}

// ============================================================================
// LAYER C: Baked 1024x1024 High/Mid 2D Cloud Maps (Genera 7..11)
// ============================================================================
vec2 sampleHighMidMap(vec2 xz, int genus) {
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 7) {
        // ALTOCUMULUS: mid_clouds_1024_rgba.png (R = density, G = dome height)
        vec4 m = texture(uMidClouds2D, (xz + w * 0.55) / 3200.0);
        return vec2(m.r, m.g);
    } else if (genus == 8) {
        // ALTOSTRATUS: mid_clouds_1024_rgba.png (B = density, A = fibrous wave detail)
        vec4 m = texture(uMidClouds2D, (xz + w * 0.45) / 4800.0);
        return vec2(clamp(m.b * (0.82 + 0.36 * m.a), 0.0, 1.0), m.b);
    } else if (genus == 9) {
        // CIRROCUMULUS: high_clouds_1024_rgba.png (R = mackerel sky)
        float r = texture(uHighClouds2D, (xz + w * 0.85) / 4200.0).r;
        return vec2(r, r);
    } else if (genus == 10) {
        // CIRROSTRATUS: high_clouds_1024_rgba.png (G = smooth milky veil)
        float g = texture(uHighClouds2D, (xz + w * 1.10) / 6200.0).g;
        return vec2(g, g);
    } else {
        // CIRRUS (11): high_clouds_1024_rgba.png (B = primary filaments, A = secondary wisps)
        vec4 h = texture(uHighClouds2D, (xz + w * 1.35) / 5600.0);
        float c = clamp(h.b + h.a * 0.55, 0.0, 1.0);
        return vec2(c, h.b);
    }
}

// Curved planetary shell intersection prevents horizon stretching on 2D mid/high layers
float intersectSkyShell(float camY, float rdy, float layerY) {
    if (camY >= layerY || rdy <= 0.01) return -1.0;
    float r0 = PLANET_R + camY;
    float r1 = PLANET_R + layerY;
    float b = r0 * rdy;
    float c = r0 * r0 - r1 * r1;
    float disc = b * b - c;
    return (disc > 0.0) ? (-b + sqrt(disc)) : -1.0;
}

vec4 evalHighCloudLayer(vec3 ro, vec3 rd, vec3 sunDir, float cosTheta, vec3 horizLin, int genus, float yLayer, float opacityMult) {
    float baseOp = (genus == 7) ? 0.92  : (genus == 8 ? 0.78  : (genus == 9 ? 0.82   : (genus == 10 ? 0.52   : 0.88)));
    float t = intersectSkyShell(ro.y, rd.y, yLayer);
    if (t <= 0.0 || t > 22000.0) return vec4(0.0, 0.0, 0.0, 1.0);

    vec2 xz = ro.xz + rd.xz * t;
    vec2 dh = sampleHighMidMap(xz, genus);
    float d = dh.x;
    // 2-tap sun-direction height bump shading for crisp 3D lighting on high/mid clouds
    float hSun = sampleHighMidMap(xz + sunDir.xz * 55.0, genus).y;
    float lit = clamp(0.68 + (dh.y - hSun) * 2.6, 0.22, 1.35);

    float sunVis = smoothstep(-0.08, 0.05, sunDir.y) * (1.0 - uNightFactor * 0.90);
    float phase = 0.65 + 0.45 * hgPhase(cosTheta, 0.58);
    // Calibrated linear moonlight keeps high cirrus/altocumulus soft at night
    vec3 moonLit = vec3(0.035, 0.050, 0.085) * smoothstep(0.02, 0.25, -sunDir.y) * uNightFactor;
    vec3 direct = uSunLin * lit * phase * 1.15 * sunVis + moonLit;
    vec3 amb = mix(uAmbientLin * 0.70, vec3(0.85, 0.90, 0.98), 0.35) * (1.0 - uNightFactor * 0.86) + vec3(0.010, 0.016, 0.032) * uNightFactor;
    vec3 col = direct + amb;

    // Real 22-degree ice-crystal solar halo for Cirrostratus (genus 10)
    if (genus == 10) {
        float ang = acos(clamp(cosTheta, -1.0, 1.0));
        float haloR = exp(-pow((ang - 0.376) / 0.024, 2.0));
        float haloG = exp(-pow((ang - 0.386) / 0.026, 2.0));
        float haloB = exp(-pow((ang - 0.398) / 0.030, 2.0));
        vec3 haloCol = vec3(haloR * 1.15, haloG * 1.05, haloB * 1.10) * uSunLin * 0.95 * sunVis;
        col += haloCol * smoothstep(0.05, 0.25, d);
    }

    float fade = smoothstep(0.025, 0.14, rd.y) * exp(-t * 0.000085);
    float nightAlpha = mix(1.0, 0.78, uNightFactor);
    float alpha = clamp(d * baseOp * opacityMult * nightAlpha * fade, 0.0, 0.94);
    vec3 finalCol = mix(horizLin, col, exp(-t * 0.000095));
    return vec4(finalCol * alpha, 1.0 - alpha);
}

// Subtle vertical rain/virga curtains beneath Nimbostratus (genus 6)
vec4 evalRainCurtains(vec3 ro, vec3 rd, float yLow, vec3 horizLin) {
    if (uCloudGenus != 6 || ro.y > yLow || rd.y > 0.45 || rd.y < -0.15) return vec4(0.0, 0.0, 0.0, 1.0);
    float tMid = clamp((yLow - 65.0 - ro.y) / max(rd.y, 0.06), 140.0, 1800.0);
    vec2 xz = ro.xz + rd.xz * tMid + uCloudWind.xz * 0.3;
    float shaft = texture(uCloudWeatherMap, xz * vec2(0.0018, 0.00035)).g;
    float macro = texture(uCloudWeatherMap, xz * 0.00025).a;
    float mask = smoothstep(0.42, 0.82, shaft * macro * 1.55) * smoothstep(0.45, 0.05, rd.y) * smoothstep(-0.12, 0.02, rd.y);
    float alpha = mask * 0.42 * exp(-tMid * 0.00045);
    vec3 rainCol = mix(uAmbientLin * 0.35, horizLin * 0.45, 0.5) * (1.0 - uNightFactor * 0.80);
    return vec4(rainCol * alpha, 1.0 - alpha);
}


vec4 evalHighCloudLayer(vec3 ro, vec3 rd, vec3 sunDir, float cosTheta, vec3 horizLin, int genus, float opacityMult) {
    float yLayer = (genus == 7) ? 640.0 : (genus == 8 ? 580.0 : (genus == 9 ? 1200.0 : (genus == 10 ? 1160.0 : 1320.0)));
    return evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizLin, genus, yLayer, opacityMult);
}

vec4 raymarchClouds(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin) {
    float cosTheta = dot(rd, sunDir);

    // Genus 12 (Realistic Weather Auto): Dynamic multi-layer synoptic regimes
    if (uCloudGenus == 12) {
        vec3 col = vec3(0.0);
        float trans = 1.0;

        if (uLowGenus == 0 || uLowGenus == 1 || uLowGenus == 2 || uLowGenus == 4) {
            vec4 low = renderCumulusHeroLayer(ro, rd, sunDir, horizonLin, uLowGenus, uLowAlt, uLowCov);
            col = low.rgb;
            trans = low.a;
        } else if (uLowGenus == 5 || uLowGenus == 6) {
            vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uLowGenus == 6, uLowAlt, uLowCov);
            if (uLowGenus == 6) {
                vec3 stormH = mix(horizonLin, vec3(0.14, 0.17, 0.22) * (1.0 - uNightFactor * 0.85), 0.72);
                vec4 rain = evalRainCurtains(ro, rd, uLowAlt, stormH);
                float rainFade = smoothstep(0.25, 0.90, uLowCov);
                deck = vec4(rain.rgb * 0.65 * rainFade + deck.rgb * mix(1.0, rain.a, rainFade), deck.a * mix(1.0, rain.a, rainFade));
            }
            col = deck.rgb;
            trans = deck.a;
        }

        if (trans > 0.04 && uMidGenus >= 7 && uMidOpacity > 0.01) {
            vec4 mid = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uMidGenus, uMidAlt, uMidOpacity);
            col += trans * mid.rgb;
            trans *= mid.a;
        }
        if (trans > 0.04 && uHighGenus >= 9 && uHighOpacity > 0.01) {
            vec4 high = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uHighGenus, uHighAlt, uHighOpacity);
            col += trans * high.rgb;
            trans *= high.a;
        }
        return vec4(col, trans);
    }

    // Isolated 3D VDB Packs: Cumulus (0), Congestus (1), Cumulonimbus (2), Stratocumulus (4)
    if (uCloudGenus == 0 || uCloudGenus == 1 || uCloudGenus == 2 || uCloudGenus == 4) {
        return renderCumulusHeroLayer(ro, rd, sunDir, horizonLin, uCloudGenus, uCloudAltLow, uCloudCoverage);
    }

    // Seamless 3D Overcast VDB Pack: Stratus (5) & Nimbostratus (6)
    if (uCloudGenus == 5 || uCloudGenus == 6) {
        vec4 deck = renderOvercastVdbLayer(ro, rd, sunDir, horizonLin, uCloudGenus == 6, uCloudAltLow, clamp(uCloudCoverage + 0.35, 0.25, 1.0));
        if (uCloudGenus == 6) {
            vec3 stormH = mix(horizonLin, vec3(0.14, 0.17, 0.22) * (1.0 - uNightFactor * 0.85), 0.72);
            vec4 rain = evalRainCurtains(ro, rd, uCloudAltLow, stormH);
            return vec4(rain.rgb * 0.65 + deck.rgb * rain.a, deck.a * rain.a);
        }
        return deck;
    }

    // Baked 1024x1024 2D Cloud Maps (7..11): Altocumulus, Altostratus, Cirrocumulus, Cirrostratus, Cirrus
    if (uCloudGenus >= 7) {
        float manualY = (uCloudGenus == 7) ? 640.0 : (uCloudGenus == 8 ? 580.0 : (uCloudGenus == 9 ? 1200.0 : (uCloudGenus == 10 ? 1160.0 : 1320.0)));
        return evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uCloudGenus, manualY, 1.0);
    }

    float yLow = uCloudAltLow;
    float yHigh = uCloudAltLow + uCloudThick;
    float rInner = PLANET_R + yLow;
    float rOuter = PLANET_R + yHigh;
    float maxDist = (uCloudGenus >= 1 && uCloudGenus <= 3) ? 5800.0 : 3800.0;

    vec2 hitInner = intersectPlanetShell(ro.y, rd, rInner);
    vec2 hitOuter = intersectPlanetShell(ro.y, rd, rOuter);

    float tNear, tFar;
    if (ro.y < yLow) {
        if (rd.y <= -0.015 || hitInner.y <= 0.0 || hitInner.y > maxDist) {
            return evalRainCurtains(ro, rd, yLow, horizonLin);
        }
        tNear = hitInner.y;
        tFar = min(hitOuter.y, maxDist);
    } else if (ro.y <= yHigh) {
        tNear = 0.0;
        tFar = (hitInner.x > 0.0) ? min(hitInner.x, maxDist) : min(hitOuter.y, maxDist);
    } else {
        if (hitOuter.x <= 0.0) return vec4(0.0, 0.0, 0.0, 1.0);
        tNear = hitOuter.x;
        tFar = (hitInner.x > 0.0) ? hitInner.x : hitOuter.y;
        tFar = min(tFar, tNear + maxDist);
    }

    float sunVis = smoothstep(-0.08, 0.05, sunDir.y) * (1.0 - uNightFactor * 0.92);
    float stormDark = (uCloudGenus == 6) ? 0.42 : (uCloudGenus == 2 ? 0.82 : 1.0);

    // Smooth distance-proportional stepping: 3.5m near camera (no streaks/dots!), up to 50m far away
    float firstDt = clamp(tNear * 0.025, 3.5, 24.0);
    float t = max(tNear, tNear + firstDt * (ignHash(gl_FragCoord.xy) - 0.5));
    vec3 accumLight = vec3(0.0);
    float trans = 1.0;

    for (int i = 0; i < 64; i++) {
        if (t > tFar || trans < 0.015) break;
        float dt = clamp(t * 0.032, 3.5, 50.0);

        vec3 p = ro + rd * t;
        vec3 rel = vec3(p.x - ro.x, p.y + PLANET_R, p.z - ro.z);
        float alt = length(rel) - PLANET_R;
        float hFrac = (alt - yLow) / max(yHigh - yLow, 1.0);

        if (hFrac > 0.0 && hFrac < 1.0) {
            // Smooth 28m near-camera fade prevents whiteout when flying right at Y=192
            float nearFade = smoothstep(0.0, 28.0, t);
            float dens = sampleCloudDensity(p, hFrac, yLow, yHigh, true) * nearFade;
            if (dens > 0.0005) {
                float sunOD = marchSunOpticalDepth(p, ro, sunDir, yLow, yHigh);
                float directEnergy = multiScatterDirect(sunOD * 1.10, cosTheta);
                float powder = mix(1.0, 0.60 + 0.40 * (1.0 - exp(-dens * 14.0)), smoothstep(0.30, -0.45, cosTheta));

                vec3 directCol = uSunLin * directEnergy * powder * 1.45 * sunVis * stormDark;
                // Sculpted vertical ambient: cool shadowed undersides, bright sunlit crests
                vec3 topAmb = mix(uAmbientLin, vec3(0.88, 0.92, 0.99), 0.32) * stormDark;
                vec3 botAmb = mix(uAmbientLin * 0.38, horizonLin * 0.36, 0.35) * stormDark;
                vec3 ambCol = mix(botAmb, topAmb, smoothstep(0.0, 0.82, hFrac)) * (1.0 - uNightFactor * 0.82);
                vec3 scatterCol = (directCol + ambCol) * dens;

                float stepTrans = exp(-dens * dt);
                vec3 stepInt = (scatterCol - scatterCol * stepTrans) / max(dens, 1e-5);
                accumLight += trans * stepInt;
                trans *= stepTrans;
            }
        }
        t += dt;
    }

    // Add subtle high Cirrus wisps behind fair-weather Cumulus (genus 0)
    if (uCloudGenus == 0 && trans > 0.05) {
        vec4 cirrus = evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, 11, 0.38);
        accumLight += trans * cirrus.rgb;
        trans *= cirrus.a;
    }

    // Smooth aerial perspective dissolve into horizon haze
    float aerialFade = exp(-tNear * 0.00032);
    vec3 finalLin = mix(horizonLin * (1.0 - trans), accumLight, aerialFade);

    // Composite Nimbostratus rain curtains in front of the storm deck
    if (uCloudGenus == 6) {
        vec4 rain = evalRainCurtains(ro, rd, yLow, horizonLin);
        finalLin = rain.rgb + finalLin * rain.a;
        trans *= rain.a;
    }
    return vec4(finalLin, trans);
}

void main() {
    vec3 rd = normalize(vRayDir);
    vec3 sun = normalize(uSunDir);
    float hazeAmp = clamp(uHazeDensity > 0.001 ? uHazeDensity : 0.55, 0.0, 1.0);

    float elev = clamp(rd.y, 0.0, 1.0);
    vec2 rdH = normalize(rd.xz + vec2(1e-5));
    vec2 sunH = normalize(sun.xz + vec2(1e-5));
    float sunHorizAlign = max(dot(rdH, sunH), 0.0);
    float horizonBand = exp(-elev * mix(5.2, 2.7, uSunsetFactor));
    float warmGlow = pow(sunHorizAlign, mix(2.4, 1.35, uSunsetFactor)) * horizonBand;

    vec3 horizDirCol = mix(
        uSkyHorizon,
        uSkyHorizonWarm,
        clamp(warmGlow * (0.42 + 0.54 * uSunsetFactor) + uSunsetFactor * 0.20, 0.0, 1.0)
    );
    float dayHumid = (1.0 - uSunsetFactor) * (1.0 - uNightFactor) * hazeAmp;
    horizDirCol = mix(horizDirCol, vec3(0.84, 0.89, 0.94), dayHumid * 0.32 * exp(-elev * 7.5));

    vec3 skyCol = mix(horizDirCol, uSkyMid, smoothstep(0.0, 0.36, elev));
    skyCol = mix(skyCol, uSkyZenith, smoothstep(0.22, 0.86, elev));
    // Ground-haze shading below the horizon so flying at Y=192 never shows a blinding white void
    skyCol = mix(skyCol, mix(uSkyMid * 0.58, horizDirCol * 0.72, 0.5), smoothstep(0.0, -0.30, rd.y));

    // Smooth twilight horizon belt right after sunset so sky matches Minecraft's warm terrain fog
    float twilightBand = smoothstep(-0.22, -0.02, sun.y) * smoothstep(0.12, -0.02, sun.y);
    float horizMask = exp(-abs(rd.y) * 9.0);
    skyCol += vec3(0.55, 0.28, 0.16) * twilightBand * horizMask * 0.65;
    // Overcast storm sky darkening for Nimbostratus (eliminates bright white horizon gap)
    if (uStormDarken > 0.01) {
        skyCol = mix(skyCol, vec3(0.28, 0.32, 0.38) * (1.0 - uNightFactor * 0.88), uStormDarken * 0.78);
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

    float sunAbove = smoothstep(-0.10, 0.03, sun.y);
    float discVis = smoothstep(-0.022, 0.012, sun.y) * smoothstep(-0.008, 0.018, rd.y);
    float mieGlow = sd9 * (0.10 + 0.18 * uSunsetFactor) * sunAbove
                  + sd64 * (0.18 + 0.16 * uSunsetFactor) * sunAbove;
    float discCore = smoothstep(0.99968, 0.99988, sunDot) * discVis;
    float discHalo = smoothstep(0.99920, 0.99972, sunDot) * discVis;
    vec3 sunDiscCol = mix(uSunColor, vec3(1.0, 0.96, 0.86), discCore * 0.85) * (discHalo * 0.55 + discCore * 0.95);

    skyCol += (uSunColor * mieGlow + sunDiscCol) * (1.0 - uNightFactor * 0.94);

    // Composite in linear HDR space, then apply ACES filmic tone mapping
    vec3 skyLin = pow(max(skyCol, vec3(0.0)), vec3(2.2));
    vec3 horizLin = pow(max(horizDirCol, vec3(0.0)), vec3(2.2));
    vec4 clouds = raymarchClouds(uCamPos, rd, sun, horizLin);
    vec3 hdrCol = skyLin * clouds.a + clouds.rgb;
    vec3 mapped = acesFilm(hdrCol * mix(0.94, 1.35, uNightFactor));
    fragColor = vec4(pow(max(mapped, vec3(0.0)), vec3(1.0 / 2.2)), 1.0);
}
