#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform vec3 uSunDir;
uniform vec3 uCamPos;
uniform vec3 uCloudWind;
uniform int uCloudGenus;
uniform float uCloudAltLow;
uniform float uCloudCoverage;
uniform float uCloudDensityMult;
uniform float uCloudCellSize;
uniform vec3 uCloudScaleMeters;
uniform float uCloudSizeMult;
uniform vec3 uCloudSeed;

uniform int uLowGenus;
uniform float uLowAlt;
uniform float uLowCov;
uniform int uMidGenus;
uniform float uMidAlt;
uniform float uMidOpacity;
uniform float uFrontLead;
uniform float uFrontStrength;
uniform float uRainMorph;
uniform float uSupercellActive;
uniform vec3 uSupercellPos;
uniform int uSupercellVariant;

uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;

uniform sampler2D uCloudWeatherMap;
uniform sampler3D uCumulusHero3D;
uniform sampler2D uMidClouds2D;
uniform sampler3D uStormHero3D;
uniform sampler3D uOvercastHero3D;

vec2 getStormWindDir() {
    float l2 = dot(uCloudWind.xz, uCloudWind.xz);
    return (l2 > 1e-4) ? (uCloudWind.xz * inversesqrt(l2)) : vec2(0.93473, 0.35536);
}

vec3 cumulusHash32(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yzz) * p3.zyx);
}

float evalOrganicRainFront(vec2 worldXZ, vec2 camXZ) {
    float warp = (texture(uCloudWeatherMap, (worldXZ - uCloudWind.xz * 0.35) * 0.00014).a - 0.5) * 3200.0;
    float distBehind = (uFrontLead + warp) - dot(worldXZ - camXZ, getStormWindDir());
    float spatial = smoothstep(-900.0, 2400.0, distBehind) * uFrontStrength;
    return clamp(max(spatial, uRainMorph), 0.0, 1.0);
}

float evalHeroCloudOD(vec3 pBase, vec3 sunDir, int genus, float baseY, float coverage, bool rainHandoff) {
    float cellSize = max(uCloudCellSize, 400.0);
    float cSz = clamp(uCloudSizeMult > 0.01 ? uCloudSizeMult : 1.0, 0.6, 1.8);
    float layerH = ((genus == 1) ? 490.0 : (genus == 3 ? 270.0 : 165.0)) * cSz;
    float pathLen = layerH / max(sunDir.y, 0.14);
    float ds = pathLen * 0.25;

    const vec3 CUMULUS_SCALES[4] = vec3[4](
        vec3(290.0, 152.0, 420.0), vec3(220.0, 110.0, 310.0),
        vec3(365.0, 155.0, 460.0), vec3(250.0, 126.0, 340.0)
    );
    const float CUMULUS_DENS[4] = float[4](0.165, 0.165, 0.155, 0.165);

    const vec3 CONGESTUS_SCALES[4] = vec3[4](
        vec3(459.0, 418.0, 567.0), vec3(392.0, 459.0, 513.0),
        vec3(540.0, 392.0, 729.0), vec3(432.0, 473.0, 594.0)
    );
    const float CONGESTUS_DENS[4] = float[4](0.105, 0.105, 0.100, 0.110);

    const vec3 SC_SCALES[4] = vec3[4](
        vec3(1150.0, 244.0, 1010.0), vec3(1190.0, 210.0, 1045.0),
        vec3(1295.0, 226.0,  685.0), vec3(1115.0, 270.0, 1045.0)
    );
    const float SC_DENS[4] = float[4](0.098, 0.092, 0.094, 0.112);

    const vec4 VAR_MASKS[4] = vec4[4](
        vec4(1.0, 0.0, 0.0, 0.0), vec4(0.0, 1.0, 0.0, 0.0),
        vec4(0.0, 0.0, 1.0, 0.0), vec4(0.0, 0.0, 0.0, 1.0)
    );
    const float fracSteps[4] = float[4](0.14, 0.36, 0.60, 0.84);

    float spawnCov = (genus == 3) ? clamp(coverage + 0.28, 0.65, 0.96)
                   : (genus == 1) ? clamp(coverage * 0.72, 0.18, 0.42)
                   : coverage;
    float jitterAmt = (genus == 3) ? 0.10 : 0.26;
    vec2 seedCellOff = floor(uCloudSeed.xy * 0.01);
    float od = 0.0;

    for (int i = 0; i < 4; ++i) {
        vec3 p = pBase + sunDir * (fracSteps[i] * pathLen);
        vec2 cell = floor((p.xz - uCloudWind.xz) / cellSize);
        vec2 seededCell = cell + seedCellOff;
        vec3 rnd = cumulusHash32(seededCell);
        if (rnd.x > spawnCov) continue;

        vec2 cellCenterXZ = (cell + 0.5) * cellSize + (rnd.yz - 0.5) * (cellSize * jitterAmt) + uCloudWind.xz;
        float cellRain = rainHandoff ? evalOrganicRainFront(cellCenterXZ, uCamPos.xz) : 0.0;
        float cellKeep = 1.0 - smoothstep(0.18, 0.78, cellRain);
        if (cellKeep <= 0.02) continue;

        vec3 rnd2 = cumulusHash32(seededCell + vec2(43.1, 79.7) + uCloudSeed.z);
        int varIdx = int(floor(fract(rnd2.x * 11.3 + rnd2.y * 23.7 + rnd.z * 7.1) * 4.0)) & 3;
        float baseDens = (genus == 1) ? CONGESTUS_DENS[varIdx] : (genus == 3 ? SC_DENS[varIdx] : CUMULUS_DENS[varIdx]);
        vec3 baseScale = (genus == 1) ? CONGESTUS_SCALES[varIdx] : (genus == 3 ? SC_SCALES[varIdx] : CUMULUS_SCALES[varIdx]);

        vec3 stretch = (genus == 3)
            ? vec3(mix(0.95, 1.12, rnd.z), mix(0.90, 1.12, rnd2.z), mix(0.95, 1.12, rnd2.x))
            : vec3(mix(0.84, 1.18, rnd.z), mix(0.86, 1.16, rnd2.z), mix(0.84, 1.18, rnd2.x));
        vec3 cloudScale = baseScale * stretch * cSz * (1.0 + cellRain * 0.25);
        float cellBaseY = baseY + (rnd2.z - 0.5) * (genus == 3 ? 12.0 : 22.0);

        float angle = rnd.y * 6.28318530718;
        float cA = cos(angle), sA = sin(angle);
        mat2 rotXZ = mat2(cA, -sA, sA, cA);
        vec2 mirrorXZ = vec2(rnd2.x > 0.5 ? 1.0 : -1.0, rnd2.y > 0.5 ? 1.0 : -1.0);
        vec3 localP = p - vec3(cellCenterXZ.x, cellBaseY, cellCenterXZ.y);
        vec2 rXZ = (rotXZ * localP.xz) * mirrorXZ;
        vec3 uvw = vec3(rXZ.x / cloudScale.x + 0.5, localP.y / cloudScale.y, rXZ.y / cloudScale.z + 0.5);
        if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) continue;

        float d = dot(texture(uCumulusHero3D, uvw), VAR_MASKS[varIdx]);
        od += d * ((uCloudDensityMult * (baseDens / 0.16) * cellKeep) / cSz) * ds * 0.46;
    }
    return od;
}

float evalOvercastOD(vec3 pBase, vec3 sunDir, float yLow, bool isNimbo, float deckCov, bool useFront) {
    float thick = isNimbo ? 320.0 : 120.0;
    float tile = isNimbo ? 1650.0 : 1350.0;
    float baseDens = (isNimbo ? 0.095 : 0.036) * (uCloudDensityMult / 0.16) * clamp(deckCov, 0.08, 1.0);
    float pathLen = thick / max(sunDir.y, 0.16);
    float ds = pathLen / 3.0;
    float od = 0.0;

    for (int i = 0; i < 3; ++i) {
        float h = (float(i) + 0.5) / 3.0;
        vec3 p = pBase + sunDir * ((yLow + h * thick - pBase.y) / max(sunDir.y, 0.14));
        float frontMask = useFront ? evalOrganicRainFront(p.xz, uCamPos.xz) : 1.0;
        if (frontMask <= 0.01) continue;
        vec2 uvXZ = (p.xz + uCloudSeed.xy - uCloudWind.xz * 0.45) / tile;
        vec4 s = texture(uOvercastHero3D, vec3(uvXZ.x, h, uvXZ.y));
        float blend = 0.5 + 0.5 * sin(uvXZ.x * 1.7 + uvXZ.y * 1.3);
        float d = isNimbo ? mix(s.b, s.a, blend) : mix(s.r, s.g, blend);
        od += d * frontMask * baseDens * ds * 0.42;
    }
    return od;
}

float evalSupercellOD(vec3 pBase, vec3 sunDir) {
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
    float scSz = clamp(uCloudSizeMult > 0.01 ? uCloudSizeMult : 1.0, 0.6, 1.8);
    vec3 sc = ANVIL_SCALES[vIdx] * scSz;
    vec3 bMin = vec3(uSupercellPos.x - sc.x * 0.5, uSupercellPos.y, uSupercellPos.z - sc.z * 0.5);
    vec3 bMax = vec3(uSupercellPos.x + sc.x * 0.5, uSupercellPos.y + sc.y, uSupercellPos.z + sc.z * 0.5);

    vec3 safeDir = vec3(
        abs(sunDir.x) > 1e-5 ? sunDir.x : 1e-5,
        max(sunDir.y, 0.12),
        abs(sunDir.z) > 1e-5 ? sunDir.z : 1e-5
    );
    vec3 invD = 1.0 / safeDir;
    vec3 t0 = (bMin - pBase) * invD;
    vec3 t1 = (bMax - pBase) * invD;
    float tEnter = max(max(min(t0.x, t1.x), max(min(t0.y, t1.y), min(t0.z, t1.z))), 0.0);
    float tExit  = min(min(max(t0.x, t1.x), min(max(t0.y, t1.y), max(t0.z, t1.z))), 14000.0);
    if (tExit <= tEnter) return 0.0;

    float ds = (tExit - tEnter) * 0.25;
    float dens = (0.030 / scSz) * (uCloudDensityMult / 0.16) * uSupercellActive;
    float od = 0.0;
    for (int i = 0; i < 4; ++i) {
        vec3 p = pBase + safeDir * (tEnter + (float(i) + 0.5) * ds);
        vec3 lp = p - uSupercellPos;
        vec3 uvw = vec3(lp.x / sc.x + 0.5, lp.y / sc.y, lp.z / sc.z + 0.5);
        if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) continue;
        od += dot(texture(uStormHero3D, uvw), VAR_MASKS[vIdx]) * dens * ds * 0.56;
    }
    return od;
}

float evalMid2DOD(vec3 pBase, vec3 sunDir, int genus, float midAlt, float op) {
    if (op <= 0.01 || (genus != 6 && genus != 7)) return 0.0;
    float dt = max(0.0, midAlt - pBase.y) / max(sunDir.y, 0.14);
    vec2 xz = pBase.xz + sunDir.xz * dt + uCloudSeed.xy;
    vec2 w = uCloudWind.xz * 1.4;
    if (genus == 6) {
        vec2 uv = (xz - w * 0.55) / 3200.0;
        float r = texture(uMidClouds2D, uv).r;
        float skyLanes = smoothstep(0.28, 0.76, texture(uCloudWeatherMap, uv * 0.34 + vec2(0.13, 0.41)).a);
        return r * skyLanes * op * 0.75;
    } else {
        vec4 m = texture(uMidClouds2D, (xz - w * 0.45) / 5200.0);
        return clamp(m.b * (0.82 + 0.36 * m.a), 0.0, 1.0) * op * 0.85;
    }
}

void main() {
    vec3 sun = normalize(uSunDir);
    if (sun.y <= 0.005) {
        fragColor = vec4(1.0);
        return;
    }

    vec2 worldXZ = uShadowCenterXZ + (vUv - 0.5) * uShadowSpan;
    vec3 pBase = vec3(worldXZ.x, uShadowRefY, worldXZ.y);
    float totalOD = 0.0;

    if (uCloudGenus == 11 || uCloudGenus == 2) {
        bool rainActive = (uCloudGenus == 11) && (uFrontStrength > 0.01 || uRainMorph > 0.01);
        if (uLowGenus == 0 || uLowGenus == 1 || uLowGenus == 3) {
            totalOD += evalHeroCloudOD(pBase, sun, uLowGenus, uLowAlt, uLowCov, rainActive);
        } else if (uLowGenus == 4 || uLowGenus == 5) {
            totalOD += evalOvercastOD(pBase, sun, uLowAlt, uLowGenus == 5, uLowCov, false);
        }
        if (rainActive) {
            totalOD += evalOvercastOD(pBase, sun, 162.0, true, 0.96, true);
        }
        totalOD += evalSupercellOD(pBase, sun);
        totalOD += evalMid2DOD(pBase, sun, uMidGenus, uMidAlt, uMidOpacity);
    } else if (uCloudGenus == 0 || uCloudGenus == 1 || uCloudGenus == 3) {
        totalOD += evalHeroCloudOD(pBase, sun, uCloudGenus, uCloudAltLow, uCloudCoverage, false);
    } else if (uCloudGenus == 4 || uCloudGenus == 5) {
        totalOD += evalOvercastOD(pBase, sun, uCloudAltLow, uCloudGenus == 5, clamp(uCloudCoverage + 0.35, 0.25, 1.0), false);
    } else if (uCloudGenus == 6 || uCloudGenus == 7) {
        float yM = (uCloudGenus == 6) ? 700.0 : 640.0;
        totalOD += evalMid2DOD(pBase, sun, uCloudGenus, yM, 1.0);
    }

    float trans = exp(-totalOD * 1.15);
    fragColor = vec4(trans, trans, trans, 1.0);
}