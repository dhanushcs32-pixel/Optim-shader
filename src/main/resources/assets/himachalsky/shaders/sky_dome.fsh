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

float cumulusSampleCell(vec3 localPos, vec3 invHalfScale, mat2 rotXZ, vec2 mirrorXZ, vec3 warpOff, bool doDetail) {
    vec2 rXZ = (rotXZ * localPos.xz) * mirrorXZ;
    vec3 uvw = vec3(
        rXZ.x * invHalfScale.x * 0.5 + 0.5,
        localPos.y * invHalfScale.y * 0.5,
        rXZ.y * invHalfScale.z * 0.5 + 0.5
    );
    if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) {
        return 0.0;
    }
    float d = texture(uCumulusHero3D, uvw).r;
    if (doDetail && d > 0.005) {
        // Subtle per-cell 3D Worley edge erosion breaks up identical silhouettes while keeping 0 borders intact
        float det = texture(uCloudDetail3D, uvw * 2.6 + warpOff).r;
        d = clamp(d - (1.0 - det) * 0.13 * (1.0 - d), 0.0, 1.0);
    }
    return d;
}

vec4 renderCumulusHeroLayer(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin) {
    float baseY = uCloudAltLow;
    float topY  = baseY + uCloudScaleMeters.y * 1.34;

    if (ro.y < baseY && rd.y <= 0.004) return vec4(0.0, 0.0, 0.0, 1.0);
    if (ro.y > topY  && rd.y >= -0.004) return vec4(0.0, 0.0, 0.0, 1.0);

    float safeRy = abs(rd.y) > 1e-5 ? rd.y : (rd.y >= 0.0 ? 1e-5 : -1e-5);
    float tSlab0 = (baseY - ro.y) / safeRy;
    float tSlab1 = (topY  - ro.y) / safeRy;
    float tLayerEnter = max(min(tSlab0, tSlab1), 0.0);
    float tLayerExit  = min(max(tSlab0, tSlab1), 6500.0);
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
    // Balanced exposure so sunlit crests stay crisp instead of blowing out to flat white
    vec3 sunRadiance  = uSunLin * 1.48 * sunVis;
    vec3 skyZenithCol = mix(uAmbientLin * 0.82, vec3(0.68, 0.80, 0.96), 0.24) * (1.0 - uNightFactor * 0.82);
    vec3 skyUnderCol  = mix(uAmbientLin * 0.18, horizonLin * 0.26, 0.24) * (1.0 - uNightFactor * 0.85);

    const float sunFrac[6] = float[6](0.025, 0.06, 0.12, 0.22, 0.38, 0.65);

    vec3 totalScat = vec3(0.0);
    float totalT = 1.0;

    // Walk up to 18 cells front-to-back so diagonal horizon rays never clip early
    for (int cStep = 0; cStep < 18; ++cStep) {
        if (totalT < 0.015) break;

        vec3 rnd = cumulusHash32(cell);
        if (rnd.x <= uCloudCoverage) {
            float angle = rnd.y * 6.28318530718;
            mat2 rotXZ = mat2(cos(angle), -sin(angle), sin(angle), cos(angle));

            vec3 rnd2 = cumulusHash32(cell + 17.3);
            vec2 mirrorXZ = vec2(rnd2.z > 0.5 ? 1.0 : -1.0, fract(rnd.x * 31.7) > 0.5 ? 1.0 : -1.0);
            vec3 warpOff = vec3(rnd.z, rnd2.x, rnd2.y);

            // Non-uniform 3D stretching creates flatter, wider, and taller variations per cell
            vec3 scaleJitter = vec3(
                mix(0.76, 1.24, rnd.z),
                mix(0.72, 1.30, rnd2.x),
                mix(0.76, 1.24, rnd2.y)
            );
            vec3 cloudScale = uCloudScaleMeters * scaleJitter;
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
                    float d = cumulusSampleCell(localP, invHalf, rotXZ, mirrorXZ, warpOff, true) * nearFade;
                    float sigmaT = d * uCloudDensityMult;
                    if (sigmaT <= 1e-4) continue;

                    float od = 0.0;
                    float prevDist = 0.0;
                    for (int s = 0; s < 6; ++s) {
                        float sDist = sunFrac[s] * sunBase;
                        float midDist = 0.5 * (prevDist + sDist);
                        float stepW = sDist - prevDist;
                        prevDist = sDist;
                        vec3 sp = localP + sunDir * midDist;
                        od += cumulusSampleCell(sp, invHalf, rotXZ, mirrorXZ, warpOff, false) * uCloudDensityMult * stepW;
                    }

                    // Stronger optical-depth contrast preserves cauliflower bump shadows
                    float ms = cumulusMultiScatter(od * 1.32, cosTheta);
                    float silverBoost = 1.0 + 0.28 * pow(max(cosTheta, 0.0), 6.0) * exp(-od * 0.85);
                    vec3 direct = sunRadiance * (ms * 4.0 * PI) * silverBoost;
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
                float farFade = smoothstep(6400.0, 4600.0, tStart);
                float cloudOpacity = (1.0 - cloudT) * farFade;
                cloudT = 1.0 - cloudOpacity;
                float aerial = exp(-tStart * 0.00028);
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
// LAYER C: Crisp High/Mid 2D Shells (Altocumulus, Altostratus, Cirro*, Cirrus)
// ============================================================================
float evalHighPattern(vec2 xz, int genus) {
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 7) {
        // ALTOCUMULUS: dappled cellular mid-level puffs
        vec2 uv = (xz + w * 0.6) * 0.00038;
        float c1 = texture(uCloudWeatherMap, uv).g;
        float c2 = texture(uCloudWeatherMap, uv * 2.3 + vec2(0.17, 0.41)).b;
        float macro = texture(uCloudWeatherMap, uv * 0.35).a;
        float puffs = smoothstep(0.32, 0.78, c1 * 0.60 + c2 * 0.40);
        return puffs * smoothstep(clamp(0.75 - uCloudCoverage * 0.85, 0.05, 0.7), 0.85, macro);
    } else if (genus == 8) {
        // ALTOSTRATUS: smooth directional ribbed wave bands
        vec2 uv = (xz + w * 0.5) * 0.00018;
        float warp = texture(uCloudWeatherMap, uv * 1.4).a * 1.6;
        float bands = 0.5 + 0.5 * sin(uv.x * 26.0 + uv.y * 8.0 + warp * 5.0);
        float veil = texture(uCloudWeatherMap, uv * 0.8 + vec2(0.0, warp * 0.12)).r;
        return clamp(mix(0.42, 0.92, bands * 0.65 + veil * 0.35) * (0.55 + uCloudCoverage * 0.55), 0.0, 0.92);
    } else if (genus == 9) {
        // CIRROCUMULUS: fine regular mackerel-sky grid of tiny ripples
        vec2 uv = (xz + w) * 0.00072;
        float wave = 0.5 + 0.5 * sin(uv.x * 16.0 + texture(uCloudWeatherMap, uv * 0.4).a * 3.5);
        float cells = texture(uCloudWeatherMap, uv * vec2(1.4, 1.9)).b;
        float fine = texture(uCloudWeatherMap, uv * 3.2).g;
        float grid = smoothstep(0.38, 0.78, cells * 0.55 + fine * 0.25 + wave * 0.25);
        float patchMask = smoothstep(clamp(0.65 - uCloudCoverage * 0.7, 0.05, 0.6), 0.82, texture(uCloudWeatherMap, uv * 0.22).a);
        return grid * patchMask;
    } else if (genus == 10) {
        // CIRROSTRATUS: thin translucent wispy ice sheet
        vec2 uv = (xz + w * 1.3) * 0.00011;
        float n1 = texture(uCloudWeatherMap, uv * vec2(1.0, 2.2)).a;
        float n2 = texture(uCloudWeatherMap, uv * 2.5 + vec2(n1 * 0.2, 0.0)).g;
        return clamp(0.18 + (n1 * 0.6 + n2 * 0.4) * 0.38, 0.0, 0.62);
    } else {
        // CIRRUS (11): feathery domain-warped wind-swept ice streaks
        vec2 uv = (xz + w * 1.5) * 0.00011;
        float curl = texture(uCloudWeatherMap, uv * 1.1).a;
        vec2 warped = uv * vec2(0.85, 3.2) + vec2(curl * 0.45, -curl * 0.28);
        float f1 = texture(uCloudWeatherMap, warped).b;
        float f2 = texture(uCloudWeatherMap, warped * 2.4 + vec2(f1 * 0.25, -f1 * 0.18)).g;
        float f3 = texture(uCloudWeatherMap, warped * 5.1).b;
        float streaks = smoothstep(0.50, 0.88, f1 * 0.50 + f2 * 0.35 + f3 * 0.15);
        float macro = smoothstep(clamp(0.70 - uCloudCoverage * 0.75, 0.05, 0.65), 0.85, curl);
        return streaks * macro;
    }
}

vec4 evalHighCloudLayer(vec3 ro, vec3 rd, vec3 sunDir, float cosTheta, vec3 horizLin, int genus, float opacityMult) {
    if (rd.y <= 0.025) return vec4(0.0, 0.0, 0.0, 1.0);
    float yLayer = (genus <= 8) ? 720.0 : 1250.0;
    float t = (yLayer - ro.y) / rd.y;
    if (t <= 0.0 || t > 22000.0) return vec4(0.0, 0.0, 0.0, 1.0);

    vec2 xz = ro.xz + rd.xz * t;
    float d = evalHighPattern(xz, genus);
    // 2-tap sun-direction height bump shading for crisp 3D lighting on high/mid clouds
    float dSun = evalHighPattern(xz + sunDir.xz * 42.0, genus);
    float lit = clamp(0.62 + (d - dSun) * 2.4, 0.18, 1.35);

    float sunVis = smoothstep(-0.08, 0.05, sunDir.y) * (1.0 - uNightFactor * 0.90);
    float phase = 0.65 + 0.45 * hgPhase(cosTheta, 0.58);
    vec3 direct = uSunLin * lit * phase * 1.15 * sunVis;
    vec3 amb = mix(uAmbientLin * 0.70, vec3(0.85, 0.90, 0.98), 0.35) * (1.0 - uNightFactor * 0.82);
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
    float alpha = clamp(d * opacityMult * fade, 0.0, 0.94);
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

vec4 raymarchClouds(vec3 ro, vec3 rd, vec3 sunDir, vec3 horizonLin) {
    float cosTheta = dot(rd, sunDir);

    // Genus 0 (Cumulus): Baked JangaFX fluid-simulated 128^3 VDB hero volume
    if (uCloudGenus == 0) {
        return renderCumulusHeroLayer(ro, rd, sunDir, horizonLin);
    }

    // High/Mid 2D genera (7..11): Altocumulus, Altostratus, Cirrocumulus, Cirrostratus, Cirrus
    if (uCloudGenus >= 7) {
        return evalHighCloudLayer(ro, rd, sunDir, cosTheta, horizonLin, uCloudGenus, 0.92);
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
    vec3 mapped = acesFilm(hdrCol * 0.94);
    fragColor = vec4(pow(max(mapped, vec3(0.0)), vec3(1.0 / 2.2)), 1.0);
}
