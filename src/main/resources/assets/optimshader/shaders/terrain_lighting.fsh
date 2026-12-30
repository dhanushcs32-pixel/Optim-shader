#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSceneDepthTex;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWorldHeightmap;
uniform sampler2D uTerrainShadowMap;

uniform mat4 uProj;
uniform mat4 uInvProj;
uniform mat4 uInvViewMat;

uniform vec3 uCamPos;
uniform vec3 uSunDir;
uniform vec3 uViewSunDir;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;
uniform float uRainMorph;

uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;
uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uHeightOriginUv;
uniform vec2 uFullInvRes;
uniform float uFogStart;
uniform float uFogFar;
uniform int uTerrainFxMode; // 0 = All (Cloud+HeightShadow+GTAO+SSSS), 1 = Cloud Only

#include "common/math.glsl"
const float HALF_PI = 1.57079632;

float fastAcos(float x) {
    float ax = abs(x);
    float r = sqrt(max(1.0 - ax, 0.0)) * (1.5707288 + ax * (-0.2121144 + ax * (0.0742610 - 0.0187293 * ax)));
    return (x < 0.0) ? (PI - r) : r;
}

float bayer4(vec2 p) {
    ivec2 c = ivec2(mod(p, 4.0));
    int idx = c.x + c.y * 4;
    const float m[16] = float[16](
         0.0,  8.0,  2.0, 10.0,
        12.0,  4.0, 14.0,  6.0,
         3.0, 11.0,  1.0,  9.0,
        15.0,  7.0, 13.0,  5.0
    );
    return (m[idx] + 0.5) / 16.0;
}

#include "common/depth.glsl"

float sampleCloudShadow(vec3 worldPos, vec3 sunDir) {
    if (sunDir.y <= 0.01) return 1.0;
    float aboveFade = 1.0 - smoothstep(uShadowRefY + 25.0, uShadowRefY + 180.0, worldPos.y);
    if (aboveFade <= 0.005) return 1.0;

    float tToRef = max(0.0, uShadowRefY - worldPos.y) / max(sunDir.y, 0.14);
    vec2 projXZ = worldPos.xz + sunDir.xz * tToRef;
    vec2 rel = (projXZ - uShadowCenterXZ) / uShadowSpan;
    vec2 uv = rel + 0.5;
    float edgeFade = 1.0 - smoothstep(0.41, 0.49, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;

    float r = 1.6 / 256.0;
    float s = textureLod(uCloudShadowMap, uv + vec2(-r, -r * 0.5), 0.0).r
            + textureLod(uCloudShadowMap, uv + vec2( r,  r * 0.5), 0.0).r
            + textureLod(uCloudShadowMap, uv + vec2(-r * 0.5,  r), 0.0).r
            + textureLod(uCloudShadowMap, uv + vec2( r * 0.5, -r), 0.0).r;
    return mix(1.0, s * 0.25, edgeFade * aboveFade);
}

// 4-tap PCF on pre-baked 72-step Shadow Horizon Map (zero dots, zero terrace acne, 4x faster!)
float computeHeightfieldShadow(vec3 worldPos, vec3 wNorm, vec3 sun, float nDotL, float viewDist, bool isCanopy) {
    if (sun.y <= 0.015 || max(uStormDarken, uRainMorph) > 0.88 || viewDist > 168.0) return 1.0;

    vec2 rel = (worldPos.xz - uHeightCenterXZ) / uHeightSpan;
    float edgeFade = 1.0 - smoothstep(0.41, 0.492, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;

    vec2 uv = (rel + 0.5) + uHeightOriginUv;
    float vertSelfBias = (1.0 - smoothstep(0.25, 0.75, wNorm.y)) * 0.62;
    float bias = 0.48 + (1.0 - clamp(nDotL, 0.0, 1.0)) * 0.32 + vertSelfBias;
    float canWeight = isCanopy ? 0.20 : 0.66;
    float r = 0.48 / max(uHeightSpan, 1.0);
    const vec2 offs[4] = vec2[4](
        vec2(-1.0, -0.5), vec2( 1.0,  0.5),
        vec2(-0.5,  1.0), vec2( 0.5, -1.0)
    );

    float occSum = 0.0;
    for (int i = 0; i < 4; ++i) {
        vec4 sh = textureLod(uTerrainShadowMap, uv + offs[i] * r, 0.0);
        float occS = 0.0;
        if (sh.r > -500.0) {
            float penS = 0.36 + max(sh.g, 1.0) * 0.038;
            occS = smoothstep(bias, bias + penS, sh.r - worldPos.y);
        }
        float occC = 0.0;
        if (sh.b > -500.0) {
            float penC = 0.52 + max(sh.a, 1.0) * 0.055;
            occC = smoothstep(0.44, 0.44 + penC, sh.b - worldPos.y) * canWeight;
        }
        occSum += max(occS, occC);
    }

    float rangeFade = 1.0 - smoothstep(134.0, 168.0, viewDist);
    return 1.0 - (occSum * 0.25) * edgeFade * rangeFade;
}

float computeGTAO(vec2 uv, vec3 vPos, vec3 vNorm, float viewDist, float jitter, ivec2 fullSize, ivec2 maxPix) {
    if (viewDist > 54.0) return 1.0;
    vec3 viewDir = normalize(-vPos);
    float radiusWorld = clamp(0.65 + viewDist * 0.032, 0.65, 2.6);
    float screenRadius = clamp((radiusWorld * abs(uProj[1][1])) / max(viewDist, 0.25), 0.008, 0.075);
    float falloffStart2 = radiusWorld * radiusWorld * 0.22;
    float falloffEnd2   = radiusWorld * radiusWorld * 1.10;
    float invFalloff    = 1.0 / max(falloffEnd2 - falloffStart2, 1e-4);

    vec2 fullSizeF = vec2(fullSize);
    float aspect = uFullInvRes.x / max(uFullInvRes.y, 1e-6);
    vec4 invPBase = uInvProj[3] - uInvProj[0] - uInvProj[1];
    vec4 invPStepX = uInvProj[0] * (uFullInvRes.x * 2.0);
    vec4 invPStepY = uInvProj[1] * (uFullInvRes.y * 2.0);
    vec4 invPC2 = uInvProj[2];
    float aoAcc = 0.0;

    float nDotV = dot(vNorm, viewDir);
    float phi0 = jitter * (PI * 0.5);
    float cPhi0 = cos(phi0), sPhi0 = sin(phi0);
    for (int s = 0; s < 2; ++s) {
        float cPhi = (s == 0) ? cPhi0 : -sPhi0;
        float sPhi = (s == 0) ? sPhi0 :  cPhi0;
        vec2 dir2D = vec2(cPhi * aspect, sPhi);
        vec3 sliceDir = vec3(cPhi, sPhi, 0.0);
        vec3 orthoDir = sliceDir - viewDir * dot(sliceDir, viewDir);
        float nDotO = dot(vNorm, orthoDir) * inversesqrt(max(dot(orthoDir, orthoDir), 1e-6));
        float projLen2 = nDotV * nDotV + nDotO * nDotO;
        if (projLen2 < 1e-8) {
            aoAcc += 1.0;
            continue;
        }
        float invProjLen = inversesqrt(projLen2);
        float cosN = clamp(nDotV * invProjLen, -1.0, 1.0);
        float sinN = nDotO * invProjLen;
        float n = ((sinN >= 0.0) ? 1.0 : -1.0) * fastAcos(cosN);

        float c1 = -1.0;
        float c2 = -1.0;

        for (int k = 1; k <= 3; ++k) {
            float frac = (float(k) - 0.35 + 0.35 * fract(jitter * 4.0 + float(s) * 0.5)) / 3.0;
            vec2 off = dir2D * (screenRadius * frac * frac);

            vec2 uv1 = uv + off;
            if (all(greaterThan(uv1, vec2(0.002))) && all(lessThan(uv1, vec2(0.998)))) {
                ivec2 p1 = clamp(ivec2(uv1 * fullSizeF), ivec2(0), maxPix);
                float d1 = texelFetch(uSceneDepthTex, p1, 0).r;
                if (d1 < 0.9999) {
                    vec4 v1 = invPBase + invPStepX * (float(p1.x) + 0.5) + invPStepY * (float(p1.y) + 0.5) + invPC2 * (d1 * 2.0 - 1.0);
                    vec3 diff = (v1.xyz / max(v1.w, 1e-6)) - vPos;
                    float len2 = dot(diff, diff);
                    if (len2 > 1e-4) {
                        float falloff = clamp((len2 - falloffStart2) * invFalloff, 0.0, 1.0);
                        float h = dot(diff, viewDir) * inversesqrt(len2) - 0.045;
                        c1 = max(c1, mix(h, -1.0, falloff));
                    }
                }
            }

            vec2 uv2 = uv - off;
            if (all(greaterThan(uv2, vec2(0.002))) && all(lessThan(uv2, vec2(0.998)))) {
                ivec2 p2 = clamp(ivec2(uv2 * fullSizeF), ivec2(0), maxPix);
                float d2 = texelFetch(uSceneDepthTex, p2, 0).r;
                if (d2 < 0.9999) {
                    vec4 v2 = invPBase + invPStepX * (float(p2.x) + 0.5) + invPStepY * (float(p2.y) + 0.5) + invPC2 * (d2 * 2.0 - 1.0);
                    vec3 diff = (v2.xyz / max(v2.w, 1e-6)) - vPos;
                    float len2 = dot(diff, diff);
                    if (len2 > 1e-4) {
                        float falloff = clamp((len2 - falloffStart2) * invFalloff, 0.0, 1.0);
                        float h = dot(diff, viewDir) * inversesqrt(len2) - 0.045;
                        c2 = max(c2, mix(h, -1.0, falloff));
                    }
                }
            }
        }

        float c2c = clamp(c2, -1.0, 1.0);
        float c1c = clamp(c1, -1.0, 1.0);
        float t1 = -fastAcos(c2c);
        float t2 =  fastAcos(c1c);
        float h1Min = n - HALF_PI;
        float h2Max = n + HALF_PI;

        float h1, negCos1;
        if (t1 <= h1Min) {
            h1 = h1Min;
            negCos1 = cosN;
        } else {
            h1 = t1;
            negCos1 = (1.0 - 2.0 * c2c * c2c) * cosN + (2.0 * c2c * sqrt(max(0.0, 1.0 - c2c * c2c))) * sinN;
        }

        float h2, negCos2;
        if (t2 >= h2Max) {
            h2 = h2Max;
            negCos2 = cosN;
        } else {
            h2 = t2;
            negCos2 = (1.0 - 2.0 * c1c * c1c) * cosN - (2.0 * c1c * sqrt(max(0.0, 1.0 - c1c * c1c))) * sinN;
        }

        float vis = 0.25 * (negCos1 + negCos2 + 2.0 * cosN + 2.0 * (h1 + h2) * sinN);
        float visMax = max(cosN + n * sinN, 1e-4);
        aoAcc += clamp(vis / visMax, 0.0, 1.0);
    }

    float distFade = 1.0 - smoothstep(32.0, 54.0, viewDist);
    return mix(1.0, clamp(aoAcc * 0.5, 0.44, 1.0), distFade);
}

float computeSSSS(vec3 vPos, vec3 vNorm, float viewDist, float nDotL, float jitter, ivec2 fullSize, ivec2 maxPix) {
    if (viewDist > 42.0) return 1.0;
    float angleFade = smoothstep(0.14, 0.38, nDotL);
    if (angleFade <= 0.01) return 1.0;

    vec2 fullSizeF = vec2(fullSize);
    float maxDist = clamp(viewDist * 0.14, 1.6, 6.5);
    float slopeBias = (1.0 - clamp(nDotL, 0.0, 1.0)) * 0.09;
    float bias = 0.11 + viewDist * 0.010 + slopeBias;
    vec3 rayOrigin = vPos + vNorm * bias;
    float minDelta = 0.11 + viewDist * 0.007;
    float maxThickness = 0.32 + viewDist * 0.025;

    vec4 c0 = uProj * vec4(rayOrigin, 1.0);
    vec4 cd = uProj * vec4(uViewSunDir, 0.0);
    vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);
    vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);

    float occ = 0.0;
    for (int i = 0; i < 8; ++i) {
        float f = (float(i) + 0.30 + 0.70 * jitter) * 0.125;
        float dist = maxDist * (f * f * 0.72 + f * 0.28);
        vec3 q = q0 + qd * dist;
        if (q.z <= 0.05) break;

        vec2 suv = q.xy / q.z;
        if (any(lessThan(suv, vec2(0.002))) || any(greaterThan(suv, vec2(0.998)))) break;

        float sceneD = texelFetch(uSceneDepthTex, clamp(ivec2(suv * fullSizeF), ivec2(0), maxPix), 0).r;
        if (sceneD >= 0.9999) continue;

        float delta = q.z - linearDist(sceneD);
        if (delta > minDelta && delta < maxThickness) {
            float edge = smoothstep(0.0, 0.06, min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y)));
            float weight = (1.0 - f * 0.45) * edge;
            occ = max(occ, weight);
            if (occ > 0.95) break;
        }
    }

    float distFade = 1.0 - smoothstep(24.0, 42.0, viewDist);
    return 1.0 - occ * distFade * angleFade;
}

void main() {
    ivec2 fullSize = textureSize(uSceneDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    ivec2 fullPix  = clamp(ivec2(vUv * vec2(fullSize)), ivec2(0), maxPix);
    vec2  exactUv  = (vec2(fullPix) + 0.5) * uFullInvRes;

    float depth = texelFetch(uSceneDepthTex, fullPix, 0).r;
    if (depth >= 0.9999) {
        fragColor = vec4(1.0);
        return;
    }

    vec3 vPos = reconstructViewPos(exactUv, depth);
    float linZ = -vPos.z;
    float viewDist = length(vPos);
    float depthPack = sqrt(clamp(linZ / 256.0, 0.0, 1.0));

    if (viewDist >= uFogFar) {
        fragColor = vec4(1.0, 1.0, 1.0, depthPack);
        return;
    }
    if ((uTerrainFxMode == 3 || uTerrainFxMode == 4) && viewDist >= 54.0) {
        fragColor = vec4(1.0, 1.0, 1.0, depthPack);
        return;
    }
    float aerialStart = min(uFogStart * 0.48, 76.0);
    float aerialEnd   = max(min(uFogStart * 0.96, 172.0), aerialStart + 16.0);
    if (uTerrainFxMode != 3 && uTerrainFxMode != 4 && viewDist >= aerialEnd) {
        fragColor = vec4(1.0, 1.0, 1.0, depthPack);
        return;
    }

    vec3 vNorm = reconstructViewNormal(uSceneDepthTex, fullPix, maxPix, exactUv, uFullInvRes, vPos);

    // Fast Nether cavern (3) & End vacuum (4) GTAO-only paths (skips cloud/sun/heightmap shadows)
    if (uTerrainFxMode == 3 || uTerrainFxMode == 4) {
        float jitterN = bayer4(gl_FragCoord.xy);
        float aoN = computeGTAO(exactUv, vPos, vNorm, viewDist, jitterN, fullSize, maxPix);
        vec3 aoTint = (uTerrainFxMode == 4) ? vec3(0.74, 0.80, 0.92) : vec3(0.84, 0.78, 0.80);
        float aoFloor = (uTerrainFxMode == 4) ? 0.68 : 0.74;
        vec3 aoMultN = mix(aoTint, vec3(1.0), aoN) * mix(aoFloor, 1.0, aoN);
        float fogTN = (uTerrainFxMode == 4) ? 0.0 : clamp((viewDist - uFogStart) / max(uFogFar - uFogStart, 1.0), 0.0, 1.0);
        fogTN = fogTN * fogTN * (3.0 - 2.0 * fogTN);
        fragColor = vec4(mix(aoMultN, vec3(1.0), fogTN), depthPack);
        return;
    }

    vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);

    vec3 worldPos = uCamPos + (uInvViewMat * vec4(vPos, 1.0)).xyz;
    vec3 sun = normalize(uSunDir);

    vec2 hmNudgeXZ = wNorm.xz * (0.28 * (1.0 - abs(wNorm.y)));
    vec2 hmRel = (worldPos.xz + hmNudgeXZ - uHeightCenterXZ) / uHeightSpan;
    float skyExposed = 1.0;
    bool isCanopy = false;
    bool isWaterBed = false;
    float waterSurfY = worldPos.y;
    if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
        vec4 hm = textureLod(uWorldHeightmap, (hmRel + 0.5) + uHeightOriginUv, 0.0);
        if (hm.r > -500.0) {
            skyExposed = smoothstep(hm.r - 1.75, hm.r - 0.55, worldPos.y);
            if (hm.a > 1.5 && worldPos.y <= hm.r + 0.50) {
                isWaterBed = true;
                waterSurfY = hm.r + 0.65;
                skyExposed = max(skyExposed, smoothstep(hm.r - 36.0, hm.r - 12.0, worldPos.y));
            } else if (hm.a > 0.5 && hm.a < 1.5 && worldPos.y > hm.r + 1.0) {
                isCanopy = true;
            }
        }
    }
    vec3 shadowTestPos = isWaterBed
        ? vec3(worldPos.x, waterSurfY, worldPos.z)
        : (worldPos + vec3(hmNudgeXZ.x, 0.0, hmNudgeXZ.y));
    float outdoorSunMask = skyExposed * smoothstep(-0.35, 0.05, wNorm.y);

    float jitter = bayer4(gl_FragCoord.xy);
    float sunVis = smoothstep(0.01, 0.14, sun.y) * (1.0 - uNightFactor * 0.96);
    float stormAmt = max(uStormDarken, uRainMorph);
    float clearSun = sunVis * (1.0 - smoothstep(0.04, 0.76, stormAmt));
    float nDotL = dot(wNorm, sun);
    float sunFacing = smoothstep(-0.10, 0.34, nDotL);

    float cloudVis = sampleCloudShadow(shadowTestPos, sun);
    float directClearSun = clearSun * smoothstep(0.12, 0.45, cloudVis);
    float heightVis = 1.0;
    float ssssVis = 1.0;
    float ao = 1.0;

    if (uTerrainFxMode == 0) {
        ao = computeGTAO(exactUv, vPos, vNorm, viewDist, jitter, fullSize, maxPix);
        if (isWaterBed) ao = mix(1.0, ao, 0.25);
        if (directClearSun > 0.02 && outdoorSunMask > 0.04) {
            if (nDotL > -0.05) {
                heightVis = computeHeightfieldShadow(shadowTestPos, wNorm, sun, nDotL, viewDist, isCanopy);
            }
            if (!isCanopy && !isWaterBed && nDotL > 0.14 && heightVis > 0.15) {
                ssssVis = computeSSSS(vPos, vNorm, viewDist, nDotL, jitter, fullSize, maxPix);
            }
        }
    }

    float directSunVis = cloudVis * heightVis * ssssVis;
    float litMask = directSunVis * sunFacing;

    float nDotVAbs = abs(dot(vNorm, normalize(-vPos)));
    float flatGraze = smoothstep(0.60, 0.88, wNorm.y) * (1.0 - smoothstep(0.05, 0.24, nDotVAbs));
    vec3 warmSunTint   = mix(vec3(1.00, 0.98, 0.93), vec3(1.00, 0.80, 0.58), uSunsetFactor);
    vec3 coolShadeTint = mix(vec3(0.73, 0.79, 0.89), vec3(0.66, 0.58, 0.76), uSunsetFactor);
    vec3 sunRelief = mix(coolShadeTint, warmSunTint, litMask);
    float sideSoften = mix(0.56, 1.0 - flatGraze * 0.45, smoothstep(0.15, 0.75, wNorm.y));
    float reliefWeight = directClearSun * outdoorSunMask * mix(0.74 * sideSoften, 0.50, litMask);
    vec3 localMult = mix(vec3(1.0), sunRelief, clamp(reliefWeight, 0.0, 0.84));
    float cloudOnlyShadow = (1.0 - cloudVis) * sunVis * outdoorSunMask * mix(0.24, 0.58, sunFacing);
    vec3 cloudTint = mix(vec3(0.74, 0.78, 0.85), vec3(0.66, 0.56, 0.68), uSunsetFactor);
    localMult = min(localMult, mix(vec3(1.0), cloudTint, clamp(cloudOnlyShadow, 0.0, 0.74)));
    float effAo = mix(ao, 1.0, flatGraze * 0.55);
    localMult *= mix(vec3(0.92, 0.95, 0.98), vec3(1.0), effAo) * mix(0.82, 1.0, effAo);

    vec3 moonDir = -sun;
    float moonVis = smoothstep(0.04, 0.22, moonDir.y) * uNightFactor * (1.0 - smoothstep(0.10, 0.88, stormAmt));
    if (uTerrainFxMode == 0 && moonVis > 0.02 && outdoorSunMask > 0.04) {
        float mDotL = dot(wNorm, moonDir);
        float moonFacing = smoothstep(-0.10, 0.35, mDotL);
        float moonShadow = (mDotL > -0.05) ? computeHeightfieldShadow(shadowTestPos, wNorm, moonDir, mDotL, viewDist, isCanopy) : 0.0;
        float moonLit = moonFacing * moonShadow;
        vec3 moonRelief = mix(vec3(0.74, 0.80, 0.92), vec3(1.00, 1.00, 1.00), moonLit);
        localMult *= mix(vec3(1.0), moonRelief, moonVis * outdoorSunMask * mix(0.65 * sideSoften, 0.45, moonLit));
    }

    if (uSunsetFactor > 0.01) {
        float skyGold = uSunsetFactor * skyExposed * (0.45 + 0.55 * clamp(wNorm.y, 0.0, 1.0)) * (1.0 - stormAmt * 0.72);
        localMult *= mix(vec3(1.0), vec3(1.00, 0.84, 0.66), skyGold * 0.34);
    }
    if (uDuskFactor > 0.01) {
        float duskHemi = uDuskFactor * smoothstep(0.25, 0.85, skyExposed) * (0.55 + 0.45 * clamp(wNorm.y, 0.0, 1.0)) * (1.0 - stormAmt * 0.55) * (1.0 - uTwilightDark * 0.40);
        vec3 duskTint = mix(vec3(0.84, 0.54, 0.78), vec3(1.00, 0.68, 0.86), clamp(nDotL * 0.5 + 0.5, 0.0, 1.0));
        localMult *= mix(vec3(1.0), duskTint, duskHemi * 0.48);
    }

    float fogT = clamp((viewDist - uFogStart) / max(uFogFar - uFogStart, 1.0), 0.0, 1.0);
    fogT = fogT * fogT * (3.0 - 2.0 * fogT);
    float aerialFade  = smoothstep(aerialStart, aerialEnd, viewDist);
    vec3 finalMult = mix(localMult, vec3(1.0), max(fogT, aerialFade));

    fragColor = vec4(finalMult, depthPack);
}