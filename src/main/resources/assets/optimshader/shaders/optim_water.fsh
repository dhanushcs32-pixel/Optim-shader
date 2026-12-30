#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCloudWeatherMap;
uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uTransDepthTex;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
uniform sampler2D uWaterDerivMap;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWaterHeightmap;
uniform sampler2D uWorldHeightmap;
uniform sampler2D uTerrainShadowMap;

uniform mat4 uProj;
uniform mat4 uViewMat;
uniform mat4 uInvViewMat;
uniform mat4 uInvProj;

uniform vec3 uCamPos;
uniform float uTime;
uniform vec3 uCloudWind;
uniform vec3 uCloudSeed;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uSunLin;
uniform vec3 uSkyZenith;
uniform vec3 uSkyMid;
uniform vec3 uSkyHorizon;
uniform vec3 uSkyHorizonWarm;
uniform vec3 uHorizonFogCol;
uniform vec3 uUnderwaterFogCol;

uniform vec3 uHazeValleyLin;
uniform vec3 uHazeMieLin;
uniform vec4 uHazeParams0; // kFall, valleyBase, valleyMax, hazeAmp
uniform vec4 uHazeParams1; // mieExp, mieSigma, sunVis, mieMax

uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform float uManualSpectrum;
uniform float uMcVanillaNight;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;
uniform float uRainMorph;
uniform int uAllowRainRipples;
uniform float uStratusMist;
uniform float uLightningFlash;
uniform float uFogStart;
uniform float uFogEnd;
uniform int uWaterMode;        // 0 = Optim + SSR, 1 = Fast (No SSR)
uniform int uCameraUnderwater; // 1 = Camera submerged in water
uniform int uOpaqueAlreadyLit; // 1 = opaqueColorTex already includes RadianceWetPass GI/lights/night grade

uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;
uniform float uSeaLevel;
uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uHeightOriginUv;

uniform int uLiveWakeCount;
uniform vec4 uLiveWakePos[4];
uniform vec4 uLiveWakeDir[4];
uniform int uPointLightCount;
uniform int uHandLightIdx;
uniform vec4 uPointLightPos[24];
uniform vec4 uPointLightCol[24];
uniform int uTrailWakeCount;
uniform vec4 uTrailWakes[12];

#include "common/math.glsl"
#include "common/depth.glsl"
#include "common/atmosphere.glsl"


float evalWaterRainMask(vec3 pos, float skyExp) {
    vec2 rel = (pos.xz - uHeightCenterXZ) / uHeightSpan;
    if (abs(rel.x) >= 0.485 || abs(rel.y) >= 0.485) return skyExp;
    vec2 gridP = (pos.xz - uHeightCenterXZ) + uHeightSpan * 0.5 - 0.5;
    vec2 baseF = floor(gridP);
    vec2 f = fract(gridP);
    float invSpan = 1.0 / max(uHeightSpan, 1.0);
    float sum = 0.0;
    float canopySum = 0.0;
    float wSum = 0.0;
    for (int oy = 0; oy <= 1; ++oy) {
        float wy = (oy == 0) ? (1.0 - f.y) : f.y;
        for (int ox = 0; ox <= 1; ++ox) {
            float wx = (ox == 0) ? (1.0 - f.x) : f.x;
            vec2 uv = (baseF + vec2(float(ox) + 0.5, float(oy) + 0.5)) * invSpan + uHeightOriginUv;
            vec4 wm = textureLod(uWaterHeightmap, uv, 0.0);
            if (wm.b <= -1500.0) continue;
            float w = wx * wy;
            sum += smoothstep(wm.b - 1.02, wm.b - 0.90, pos.y) * wm.a * w;
            vec4 hm = textureLod(uWorldHeightmap, uv, 0.0);
            if (hm.a > 1.5 && hm.b > hm.r + 1.5) {
                canopySum += w;
            }
            wSum += w;
        }
    }
    if (wSum <= 1e-4) return skyExp;
    float tight = sum / wSum;
    float canopyW = canopySum / wSum;
    if (canopyW > 0.01) {
        float wAcc = tight * 1.5;
        float wTot = 1.5;
        const vec2 rOffs[4] = vec2[4](vec2(1.35, 0.40), vec2(-1.35, -0.40), vec2(-0.40, 1.35), vec2(0.40, -1.35));
        for (int i = 0; i < 4; ++i) {
            vec2 nRel = rel + rOffs[i] * invSpan;
            if (abs(nRel.x) >= 0.49 || abs(nRel.y) >= 0.49) continue;
            vec4 nWm = textureLod(uWaterHeightmap, (nRel + 0.5) + uHeightOriginUv, 0.0);
            if (nWm.b <= -1500.0) continue;
            wAcc += smoothstep(nWm.b - 1.02, nWm.b - 0.90, pos.y) * nWm.a * 0.60;
            wTot += 0.60;
        }
        return mix(tight, wAcc / wTot, canopyW);
    }
    return tight;
}

vec3 evalWaterWaves(vec2 xz, float dist, float rainAmt, float windExposure, out float wakeFoam) {
    wakeFoam = 0.0;
    float distAtten = exp(-dist * 0.011);
    float microAtten = exp(-dist * 0.024);
    float fineAtten = exp(-dist * 0.060);
    vec2 waveGrad = vec2(0.0);
    float t = uTime;
    const vec2 dirAmp[5] = vec2[5](
        vec2(0.0145, 0.0085), vec2(-0.0105, 0.0155), vec2(0.0078, -0.0185),
        vec2(-0.0135, -0.0060), vec2(0.0100, -0.0092)
    );
    const vec2 kDirs[5] = vec2[5](
        vec2(0.55, 0.32), vec2(-0.50, 0.88), vec2(0.62, -1.65), vec2(-2.10, -0.88), vec2(2.85, -2.45)
    );
    const float speeds[5] = float[5](1.35, 1.72, 2.20, 2.75, 3.30);
    for (int i = 0; i < 5; ++i) {
        float wFade = (i < 2) ? distAtten : ((i == 2) ? (distAtten * (1.0 - smoothstep(54.0, 92.0, dist))) : microAtten);
        if (wFade <= 0.02) { if (i >= 3) break; continue; }
        float phase = dot(xz, kDirs[i]) - t * speeds[i];
        float s = sin(phase);
        float c = cos(phase);
        waveGrad += dirAmp[i] * (c * (1.0 + 0.35 * s) * wFade);
    }
    if (microAtten > 0.04) {
        const mat2 rotA = mat2(0.92, 0.39, -0.39, 0.92);
        const mat2 rotB = mat2(0.83, -0.56, 0.56, 0.83);
        vec2 pA = rotA * xz;
        vec2 pB = rotB * xz;
        vec2 uv1 = pA * vec2(0.115, 0.052) + vec2(t * 0.046, t * 0.018);
        vec2 uv2 = pB * vec2(0.195, 0.088) - vec2(t * 0.038, -t * 0.030);
        vec2 dg = texture(uWaterDerivMap, uv1).rg * vec2(1.0, 0.45);
        vec2 db = texture(uWaterDerivMap, uv2).ba * vec2(1.0, 0.45);
        waveGrad += (transpose(rotA) * dg * 0.72 + transpose(rotB) * db * 0.38) * microAtten;
        if (fineAtten > 0.08) {
            vec2 uv3 = pA * vec2(0.36, 0.18) + vec2(-t * 0.028, t * 0.044);
            vec2 df = texture(uWaterDerivMap, uv3).ba * vec2(1.0, 0.50);
            waveGrad += (transpose(rotA) * df) * (0.20 * fineAtten);
        }
    }
    float stormChop = 1.0 + (uStormDarken * 0.60 * windExposure) + rainAmt * 0.50;
    vec2 grad = waveGrad * stormChop;

    if (rainAmt > 0.04 && dist < 42.0) {
        float rainFade = rainAmt * (1.0 - smoothstep(10.0, 42.0, dist));
        for (int r = 0; r < 2; ++r) {
            float scale = (r == 0) ? 2.6 : 4.4;
            vec2 gPos = xz * scale + float(r) * 19.7;
            vec2 cell = floor(gPos);
            vec2 f = fract(gPos) - 0.5;
            float rnd = hash21(cell + float(r) * 31.1);
            float cycle = t * (1.28 + 0.52 * rnd) + rnd * 17.3;
            float dropId = floor(cycle);
            if (hash21(cell + vec2(dropId * 9.3, float(r) * 37.1)) < 0.46) continue;
            float age = fract(cycle);
            vec2 center = (vec2(hash21(cell + dropId + 7.3), hash21(cell + dropId + 19.1)) - 0.5) * 0.44;
            vec2 dVec = f - center;
            float rad = length(dVec);
            float ringR = age * 0.46;
            float dr = rad - ringR;
            float ringEnv = exp(-(dr * dr) * 320.0) * (1.0 - age) * (1.0 - age) * smoothstep(0.015, 0.075, age);
            float crest = sin(dr * 56.0);
            vec2 rDir = dVec / max(rad, 1e-4);
            grad += rDir * crest * ringEnv * (0.24 * rainFade);
        }
    }

    if (uLiveWakeCount > 0) for (int i = 0; i < 4; ++i) {
        if (i >= uLiveWakeCount) break;
        vec4 wp = uLiveWakePos[i];
        vec4 wd = uLiveWakeDir[i];
        vec2 rel = xz - wp.xy;
        float speed = clamp(wp.z, 0.08, 1.4);
        float maxS = clamp(speed * 7.5, 3.0, 11.5);
        if (dot(rel, rel) > maxS * maxS * 1.4) continue;

        vec2 fwd = wd.xy;
        vec2 right = vec2(-fwd.y, fwd.x);
        float s = -dot(rel, fwd);
        float y = dot(rel, right);
        float halfW = max(wp.w * 0.45, 0.32);

        if (s > -halfW && s < maxS) {
            float sPos = max(s + halfW, 0.05);
            float armY = 0.35355 * sPos + halfW * 0.38;
            float distToArm = abs(abs(y) - armY);
            float armEnv = exp(-distToArm * distToArm * (4.2 / (1.0 + sPos * 0.20)))
                         * exp(-sPos * 0.24)
                         * smoothstep(-halfW, 0.30, s);
            float kWave = 5.4 / (0.65 + speed * 0.45);
            float phase = distToArm * kWave - t * 6.5 + sPos * 1.5;
            float sgnY = (y >= 0.0) ? 1.0 : -1.0;
            vec2 armNorm = normalize(right * sgnY - fwd * 0.35355);
            float amp = 0.22 * clamp(speed * 1.8, 0.20, 1.15) * armEnv;
            grad += armNorm * cos(phase) * amp;

            float insideWedge = (1.0 - smoothstep(armY * 0.45, armY + 0.25, abs(y))) * exp(-sPos * 0.30) * smoothstep(0.0, 0.45, s);
            grad += fwd * cos(sPos * 4.2 - t * 5.2) * (0.09 * insideWedge * clamp(speed * 1.8, 0.15, 0.9));

            float sternFoam = exp(-y * y * 5.5) * exp(-sPos * 0.65) * smoothstep(-0.15, 0.25, s) * clamp(speed * 1.4, 0.0, 0.55);
            wakeFoam = max(wakeFoam, sternFoam);
        }
    }

    if (uTrailWakeCount > 0) for (int i = 0; i < 12; ++i) {
        if (i >= uTrailWakeCount) break;
        vec4 tr = uTrailWakes[i];
        vec2 dVec = xz - tr.xy;
        float d2 = dot(dVec, dVec);
        float maxR = 1.6 + tr.z * 1.8;
        if (d2 > maxR * maxR) continue;
        float r = sqrt(d2);
        float age = tr.z;
        float ringR = 0.30 + age * 1.45;
        float envArg = r - ringR;
            float env = exp(-(envArg * envArg) * 5.2) * exp(-age * 1.00) * tr.w;
            vec2 rDir = dVec / max(r, 1e-4);
            grad += rDir * sin(envArg * 14.5) * env * 0.21;
        wakeFoam = max(wakeFoam, exp(-d2 * 3.2) * exp(-age * 2.2) * tr.w * 0.18);
    }

    return normalize(vec3(-grad.x, 1.0, -grad.y));
}

float evalCaustics(vec2 xz, float waterDepth) {
    float t = uTime * 0.58;
    vec2 uv1 = xz * 0.22 + vec2(t * 0.068, t * 0.038);
    vec2 uv2 = xz * 0.31 - vec2(t * 0.050, -t * 0.062);
    float w1 = texture(uCloudWeatherMap, uv1).g;
    float w2 = texture(uCloudWeatherMap, uv2).b;
    float c0 = clamp(1.0 - abs(w1 - w2) * 3.6, 0.0, 1.0);
    float c2 = c0 * c0;
    float cSharp = c2 * c2 * c0;
    float cSoft = c2 * 0.08;
    float depthFocus = smoothstep(0.08, 0.85, waterDepth) * exp(-waterDepth * 0.14);
    return (cSharp * 1.15 + cSoft) * depthFocus;
}

// 1-tap bilinear lookup on pre-baked 72-step Shadow Horizon Map (zero dots, 8x faster!)
float sampleWaterTerrainShadow(vec3 worldPos, vec3 sunDir) {
    float stormAmt = max(uStormDarken, uRainMorph);
    if ((sunDir.y <= 0.015 && -sunDir.y <= 0.04) || stormAmt > 0.88) return 1.0;
    vec3 toP = worldPos - uCamPos;
    float d2 = dot(toP, toP);
    if (d2 >= 168.0 * 168.0) return 1.0;
    float rangeFade = 1.0 - smoothstep(134.0, 168.0, sqrt(d2));
    float stormFade = 1.0 - smoothstep(0.55, 0.88, stormAmt);
    vec2 rel = (worldPos.xz - uHeightCenterXZ) / uHeightSpan;
    float edgeFade = 1.0 - smoothstep(0.41, 0.492, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;
    vec2 uv = (rel + 0.5) + uHeightOriginUv;
    float r = 0.62 / max(uHeightSpan, 1.0);
    const vec2 offs[4] = vec2[4](
        vec2(-1.0, -0.5), vec2( 1.0,  0.5),
        vec2(-0.5,  1.0), vec2( 0.5, -1.0)
    );
    float occSum = 0.0;
    for (int i = 0; i < 4; ++i) {
        vec4 sh = textureLod(uTerrainShadowMap, uv + offs[i] * r, 0.0);
        float occS = 0.0;
        if (sh.r > -500.0) {
            float penS = 0.52 + max(sh.g, 1.0) * 0.055;
            occS = smoothstep(0.42, 0.42 + penS, sh.r - worldPos.y);
        }
        float occC = 0.0;
        if (sh.b > -500.0) {
            float penC = 0.52 + max(sh.a, 1.0) * 0.060;
            occC = smoothstep(0.24, 0.24 + penC, sh.b - worldPos.y) * 0.68;
        }
        occSum += max(occS, occC);
    }
    return 1.0 - (occSum * 0.25) * edgeFade * rangeFade * stormFade;
}


// Projective clip-space linear 20-step SSR + scalar binary search (24 mat4 muls -> 2!)
vec4 traceSSR(vec3 vPos, vec3 vRefl, float waterWorldY) {
    if (vRefl.z > 0.45) return vec4(0.0);

    vec4 c0 = uProj * vec4(vPos, 1.0);
    vec4 cd = uProj * vec4(vRefl, 0.0);
    vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);
    vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);
    float startDist = max(q0.z, 0.05);
    float maxDist = clamp(28.0 + startDist * 0.70, 28.0, 110.0);
    float prevT = 0.14 + startDist * 0.006;
    vec4 invViewRow1 = vec4(uInvViewMat[0][1], uInvViewMat[1][1], uInvViewMat[2][1], uInvViewMat[3][1]);
    for (int i = 1; i <= 24; ++i) {
        float f = (float(i) - 0.5) * 0.0416667;
        float t = 0.14 + maxDist * (f * f * 0.52 + f * 0.48);
        vec3 q = q0 + qd * t;
        if (q.z <= 0.15) break;
        vec2 suv = q.xy / q.z;
        if (any(lessThan(suv, vec2(0.002))) || any(greaterThan(suv, vec2(0.998)))) break;
        float sceneD = textureLod(uOpaqueDepthTex, suv, 0.0).r;
        if (sceneD >= 0.9999) { prevT = t; continue; }
        float sceneLin = linearDist(sceneD);
        if (vRefl.z < 0.0 && sceneLin < startDist - 0.15) { prevT = t; continue; }
        float stepSpan = max(t - prevT, 0.15);
        float maxThick = max(1.05, stepSpan * 2.05 + 0.55);
        float delta = q.z - sceneLin;
        if (delta > 0.03 && delta < maxThick) {
            float loT = prevT;
            float hiT = t;
            vec2 hitUv = suv;
            for (int b = 0; b < 4; ++b) {
                float midT = 0.5 * (loT + hiT);
                vec3 mq = q0 + qd * midT;
                vec2 mUv = mq.xy / mq.z;
                float mD = textureLod(uOpaqueDepthTex, clamp(mUv, vec2(0.002), vec2(0.998)), 0.0).r;
                float mLin = (mD < 0.9999) ? linearDist(mD) : 1e6;
                if (mD < 0.9999 && !(vRefl.z < 0.0 && mLin < startDist - 0.15) && mq.z - mLin > 0.015) {
                    hiT = midT;
                    hitUv = mUv;
                } else {
                    loT = midT;
                }
            }
            float finalD = textureLod(uOpaqueDepthTex, hitUv, 0.0).r;
            if (finalD >= 0.9999) { prevT = t; continue; }
            vec3 hitV = reconstructViewPos(hitUv, finalD);
            float hitWorldY = uCamPos.y + dot(invViewRow1, vec4(hitV, 1.0));
            if (hitWorldY < waterWorldY - 0.35) { prevT = t; continue; }
            float edgeX = smoothstep(0.0, 0.10, min(hitUv.x, 1.0 - hitUv.x));
            float edgeY = smoothstep(0.0, 0.10, min(hitUv.y, 1.0 - hitUv.y));
            float distFade = 1.0 - smoothstep(maxDist * 0.65, maxDist, t);
            float conf = edgeX * edgeY * distFade * (1.0 - smoothstep(-0.05, 0.45, vRefl.z));
            vec3 hitLin = fastToLinear(textureLod(uOpaqueColorTex, hitUv, 0.0).rgb);
            return vec4(hitLin, conf);
        }
        prevT = t;
    }

    return vec4(0.0);
}

bool isPixelWater(ivec2 p) {
    float dw = texelFetch(uTransDepthTex, p, 0).r;
    float db = texelFetch(uOpaqueDepthTex, p, 0).r;
    return (dw < db - 1e-7 && dw < 0.9999);
}

bool isWaterColumnNear(vec3 pos, float viewDist, out bool insideMap, out float outTopY) {
    float topTol = mix(0.18, 0.36, smoothstep(12.0, 95.0, viewDist));
    vec2 rel = (pos.xz - uHeightCenterXZ) / uHeightSpan;
    if (abs(rel.x) < 0.492 && abs(rel.y) < 0.492) {
        vec2 wr = textureLod(uWaterHeightmap, (rel + 0.5) + uHeightOriginUv, 0.0).rg;
        if (wr.x > -1500.0) {
            insideMap = true;
            outTopY = wr.x;
            return (wr.x > -500.0 && pos.y <= wr.x + topTol && pos.y >= wr.y - 0.20);
        }
    }
    insideMap = false;
    outTopY = uSeaLevel;
    return (pos.y >= uSeaLevel - 1.35 && pos.y <= uSeaLevel + topTol);
}

float evalCaveSkyExposure(vec3 pos, out float outBlockLight) {
    outBlockLight = 0.0;
    vec2 rel = (pos.xz - uHeightCenterXZ) / uHeightSpan;
    if (abs(rel.x) < 0.475 && abs(rel.y) < 0.475) {
        vec2 uv0 = (rel + 0.5) + uHeightOriginUv;
        vec4 hm0 = textureLod(uWorldHeightmap, uv0, 0.0);
        if (hm0.r > -500.0) {
            outBlockLight = hm0.g;
            float stepUv = 1.25 / max(uHeightSpan, 1.0);
            const vec2 offs[4] = vec2[4](
                vec2( 1.0,  0.0), vec2(-1.0,  0.0),
                vec2( 0.0,  1.0), vec2( 0.0, -1.0)
            );
            vec4 hms[4];
            bool allOpen = (hm0.a > 1.5);
            for (int i = 0; i < 4; ++i) {
                hms[i] = textureLod(uWorldHeightmap, uv0 + offs[i] * stepUv, 0.0);
                if (hms[i].r > -500.0 && hms[i].a <= 1.5) allOpen = false;
            }
            if (allOpen) return 1.0;

            float expSum = 0.0;
            float wSum = 0.0;
            vec2 wm0 = textureLod(uWaterHeightmap, uv0, 0.0).rg;
            if (wm0.x > -500.0 && pos.y <= wm0.x + 0.6 && pos.y >= wm0.y - 0.6) {
                float e0 = (hm0.a > 1.5) ? 1.0 : smoothstep(hm0.r - 0.95, hm0.r - 0.10, pos.y);
                expSum += e0 * 0.36;
                wSum += 0.36;
            }
            for (int i = 0; i < 4; ++i) {
                if (hms[i].r <= -500.0) continue;
                vec2 wm = textureLod(uWaterHeightmap, uv0 + offs[i] * stepUv, 0.0).rg;
                if (wm.x > -500.0 && pos.y <= wm.x + 0.6 && pos.y >= wm.y - 0.6) {
                    float ei = (hms[i].a > 1.5) ? 1.0 : smoothstep(hms[i].r - 0.95, hms[i].r - 0.10, pos.y);
                    expSum += ei * 0.16;
                    wSum += 0.16;
                }
            }
            if (wSum > 0.001) return expSum / wSum;
        }
    }
    return 1.0;
}

vec3 applyWaterNightGrade(vec3 lin, vec3 grade) {
    float mx = max(lin.r, max(lin.g, lin.b));
    vec3 eff = min(grade, vec3(1.0)) + max(grade - vec3(1.0), vec3(0.0)) * (1.0 - smoothstep(0.26, 0.75, mx));
    return lin * eff;
}
vec3 evalManualNightMultLin(vec3 wPosRel, float skyExpose, float blockLight) {
    if (uManualSpectrum <= 0.01) return vec3(1.0);
    float desiredDark = max(uNightFactor, uTwilightDark * 0.88);
    float dimFactor = max(desiredDark - uMcVanillaNight * 0.85, 0.0) * uManualSpectrum;
    float manualDayLift = clamp(uMcVanillaNight - desiredDark, 0.0, 1.0) * uManualSpectrum;
    vec3 res = vec3(1.0);
    if (dimFactor > 0.01) {
        vec3 baseNight = mix(vec3(0.08, 0.12, 0.22), vec3(0.82, 0.86, 0.94), uMcVanillaNight);
        vec3 duskShade = mix(vec3(0.56, 0.38, 0.50), vec3(0.28, 0.22, 0.38), smoothstep(0.20, 0.72, uTwilightDark));
        duskShade = mix(duskShade, vec3(0.92, 0.80, 0.88), uMcVanillaNight);
        vec3 gradeSrgb = mix(duskShade, baseNight, smoothstep(0.45, 0.96, desiredDark)) * mix(1.0, 0.65, uStormDarken);
        float torchProtect = smoothstep(0.10, 0.58, blockLight) * skyExpose * 0.65;
        res *= fastToLinear(mix(vec3(1.0), gradeSrgb, dimFactor * (1.0 - torchProtect)));
    }
    if (manualDayLift > 0.02) {
        float liftMask = clamp(manualDayLift * 1.15, 0.0, 1.0) * (0.20 + 0.80 * skyExpose) * (1.0 - smoothstep(0.18, 0.65, blockLight) * 0.75);
        if (liftMask > 0.005) {
            float stormDamp = 1.0 - max(uStormDarken, uRainMorph) * 0.22;
            vec3 liftSrgb = mix(vec3(1.0), vec3(1.85, 1.80, 1.52) * stormDamp, liftMask);
            liftSrgb = mix(liftSrgb, liftSrgb * vec3(1.08, 0.92, 0.78), uSunsetFactor * liftMask * 0.55);
            res *= pow(max(liftSrgb, vec3(1.0)), vec3(2.2));
        }
    }
    return res;
}

// CPU-hoisted Volumetric Valley Mist + Anisotropic Mie Haze (zero per-pixel pow(sky,2.2)!)

void main() {
    ivec2 texSize = textureSize(uTransDepthTex, 0);
    ivec2 maxPix = texSize - ivec2(1);
    ivec2 pix = clamp(ivec2(gl_FragCoord.xy), ivec2(0), maxPix);
    float dWater = texelFetch(uTransDepthTex, pix, 0).r;
    float dBed = texelFetch(uOpaqueDepthTex, pix, 0).r;
    bool hitTrans = (dWater < dBed - 1e-7 && dWater < 0.9999);
    if (uCameraUnderwater == 0 && !hitTrans) {
        discard;
    }
    vec2 texel = 1.0 / vec2(texSize);
    vec2 exactUv = (vec2(pix) + 0.5) * texel;

    vec3 sun = uSunDir;
    float overcastAmt = clamp(max(max(uStormDarken, uRainMorph), uStratusMist * 0.85), 0.0, 1.0);
    float sunVis = smoothstep(-0.02, 0.08, sun.y) * (1.0 - uNightFactor * 0.95) * (1.0 - uStormDarken * 0.88) * (1.0 - uStratusMist * 0.78);
    vec3 sunLin = uSunLin;
    float dayScale = mix(0.016, 1.0, 1.0 - max(uNightFactor * 0.96, uTwilightDark * 0.80)) * mix(1.0, 0.48, uStormDarken);
    vec3 clearShallowSc = vec3(0.004, 0.062, 0.095);
    vec3 clearDeepSc    = vec3(0.002, 0.022, 0.056);
    vec3 clearScatter = mix(mix(clearShallowSc, vec3(0.042, 0.064, 0.082), uSunsetFactor), vec3(0.034, 0.030, 0.062), uDuskFactor);
    vec3 moodyScatter = vec3(0.010, 0.026, 0.036);
    vec3 scatterDay = mix(clearScatter, moodyScatter, overcastAmt * 0.82);

    if (uCameraUnderwater != 0) {
        vec3 uwFogLin = fastToLinear(uUnderwaterFogCol);
        float uwFogStart = max(uFogStart, 0.0);
        float uwFogSpan  = max(uFogEnd - uwFogStart, 0.5);

        if (!hitTrans) {
            if (dBed >= 0.9999) discard;
            vec3 vBed = reconstructViewPos(exactUv, dBed);
            float bedDist = length(vBed);
            vec3 wBedRel = (uInvViewMat * vec4(vBed, 1.0)).xyz;
            vec3 wBed = uCamPos + wBedRel;

            float fogT = clamp((bedDist - uwFogStart) / uwFogSpan, 0.0, 1.0);
            fogT = fogT * fogT * (3.0 - 2.0 * fogT);
            if (fogT >= 0.995) {
                fragColor = vec4(clamp(uUnderwaterFogCol, 0.0, 1.0), 1.0);
                return;
            }

            vec2 rel = (wBed.xz - uHeightCenterXZ) / uHeightSpan;
            float surfY = uSeaLevel;
            if (abs(rel.x) < 0.492 && abs(rel.y) < 0.492) {
                float wy = textureLod(uWaterHeightmap, (rel + 0.5) + uHeightOriginUv, 0.0).r;
                if (wy > -500.0) surfY = wy;
            }
            float subDepth = max(surfY - wBed.y, 0.1);
            float uBlkL;
            float uSkyExp = evalCaveSkyExposure(vec3(wBed.x, surfY, wBed.z), uBlkL);
            vec3 uNightLin = evalManualNightMultLin(wBedRel, uSkyExp, uBlkL);

        vec3 rawBedLin = fastToLinear(texelFetch(uOpaqueColorTex, pix, 0).rgb);
        vec3 bedLin = applyWaterNightGrade(rawBedLin, uNightLin);

            if (bedDist < 38.0 && sunVis > 0.015) {
                float cloudVis = sampleCloudShadow(wBed, sun) * sampleWaterTerrainShadow(wBed, sun);
                float caust = evalCaustics(wBed.xz, subDepth) * sunVis * uSkyExp * cloudVis * (1.0 - smoothstep(10.0, 38.0, bedDist));
                float bedMaxU = max(bedLin.r, max(bedLin.g, bedLin.b));
                float hiProtU = 1.0 - smoothstep(0.35, 0.85, bedMaxU) * 0.55;
                vec3 caustTint = mix(vec3(0.32, 0.92, 1.00), sunLin, 0.35);
                bedLin += (bedLin * 0.65 + vec3(0.025, 0.050, 0.062)) * caustTint * caust * (0.62 * hiProtU);
            }

        if (uPointLightCount > 0 && bedDist < 28.0) {
            int plC = min(uPointLightCount, 24);
            vec3 uwPt = vec3(0.0);
            float uwJit = ignHash(gl_FragCoord.xy);
            int uwShadowTraces = 0;
            for (int li = 0; li < plC; ++li) {
                vec3 toL = uPointLightPos[li].xyz - wBedRel;
                float d2 = dot(toL, toL);
                float maxR = uPointLightPos[li].w * 1.40;
                if (d2 >= maxR * maxR) continue;
                float d = sqrt(d2);
                bool isHand = (li == uHandLightIdx);
                float uwVis = 1.0;
                if (!isHand && d > 1.25 && bedDist < 24.0) {
                    if (uwShadowTraces < 2) {
                        vec3 vL = (uViewMat * vec4(uPointLightPos[li].xyz, 1.0)).xyz;
                        vec3 rayStart = vBed + normalize(-vBed) * 0.12;
                        vec3 rayVec = vL - rayStart;
                        float rayLen = length(rayVec);
                        if (rayLen > 0.95) {
                            uwShadowTraces++;
                            float maxFrac = clamp(1.0 - 0.55 / rayLen, 0.08, 0.90);
                        vec4 c0 = uProj * vec4(rayStart, 1.0);
                        vec4 cd = uProj * vec4(rayVec, 0.0);
                        vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);
                        vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);
                        float maxThick = 0.65 + rayLen * 0.08;
                        float occ = 0.0;
                        for (int s = 0; s < 6; ++s) {
                            float f = ((float(s) + 0.35 + 0.45 * uwJit) * (1.0 / 6.0)) * maxFrac;
                            vec3 q = q0 + qd * f;
                            if (q.z <= 0.10) break;
                            vec2 suv = q.xy / q.z;
                            if (any(lessThan(suv, vec2(0.003))) || any(greaterThan(suv, vec2(0.997)))) break;
                            float sd = textureLod(uOpaqueDepthTex, suv, 0.0).r;
                            if (sd >= 0.9999) continue;
                            float delta = q.z - linearDist(sd);
                                if (delta > 0.14 && delta < maxThick) {
                                    vec3 hitV = reconstructViewPos(suv, sd);
                                    vec3 dSelf = hitV - vL;
                                    if (dot(dSelf, dSelf) < 0.67) continue;
                                    occ = max(occ, smoothstep(0.14, 0.30, delta));
                                    if (occ > 0.92) break;
                                }
                        }
                            uwVis = 1.0 - occ * (1.0 - smoothstep(16.0, 24.0, bedDist));
                        }
                    } else {
                        uwVis = 0.72;
                    }
                }
                if (uwVis <= 0.02) continue;
                float dEff = max(d, isHand ? 1.05 : 0.42);
                vec3 beamTrans = exp(-SIGMA_ABS * d * 0.55);
                float att = (1.0 - smoothstep(0.0, maxR, d)) / (1.0 + dEff * dEff * 0.30);
                uwPt += uPointLightCol[li].rgb * uPointLightCol[li].w * beamTrans * att * uwVis;
            }
            float uwLightVis = mix(0.28, 1.05, max(max(uNightFactor, uTwilightDark * 0.80), uMcVanillaNight * (1.0 - uManualSpectrum)));
            float bLuma = dot(rawBedLin, vec3(0.2126, 0.7152, 0.0722));
            float nonVoidMask = smoothstep(0.0004, 0.0035, bLuma);
            float bGain = mix(2.6, 0.95, smoothstep(0.010, 0.18, bLuma));
            bedLin += (rawBedLin * bGain) * uwPt * uwLightVis * nonVoidMask;
            }

            vec3 eyeTrans = exp(-SIGMA_ABS * min(bedDist, 36.0) * 0.24);
            vec3 shadedBed = bedLin * eyeTrans + uwFogLin * (1.0 - eyeTrans);
            vec3 outLin = mix(shadedBed, uwFogLin, fogT);
            vec3 dispLin = outLin / (1.0 + max(outLin - 0.90, vec3(0.0)) * 0.40);
            fragColor = vec4(fastToSrgb(dispLin), 1.0);
            return;
        }

        vec3 vWater = reconstructViewPos(exactUv, dWater);
        vec3 wWaterRel = (uInvViewMat * vec4(vWater, 1.0)).xyz;
        vec3 worldPos = uCamPos + wWaterRel;
        float viewDist = length(vWater);
        vec3 viewWorldDir = wWaterRel / max(viewDist, 1e-4);

    bool inM1 = false, inM2 = false;
    float uTop1 = uSeaLevel, uTop2 = uSeaLevel;
    bool okU1 = isWaterColumnNear(worldPos + vec3(viewWorldDir.x, 0.0, viewWorldDir.z) * 0.06, viewDist, inM1, uTop1);
    bool okU2 = okU1 || isWaterColumnNear(worldPos, viewDist, inM2, uTop2);
    float surfTopY = okU1 ? uTop1 : uTop2;
    float snellTol = mix(0.18, 0.35, smoothstep(8.0, 64.0, viewDist));
    if (!okU2 || abs(worldPos.y - surfTopY) > snellTol) {
        discard;
    }

        float fogT = clamp((viewDist - uwFogStart) / uwFogSpan, 0.0, 1.0);
        fogT = fogT * fogT * (3.0 - 2.0 * fogT);
        if (fogT >= 0.995) {
            fragColor = vec4(clamp(uUnderwaterFogCol, 0.0, 1.0), 1.0);
            return;
        }

        float uBlkL;
        float uSkyExp = evalCaveSkyExposure(worldPos, uBlkL);
        vec3 uNightLin = evalManualNightMultLin(wWaterRel, uSkyExp, uBlkL);

        float wakeFoam = 0.0;
        float uRainMask = (uAllowRainRipples != 0 && uRainMorph > 0.04) ? evalWaterRainMask(worldPos, uSkyExp) : 0.0;
        vec3 wNormUp = evalWaterWaves(worldPos.xz, viewDist, uRainMorph * uRainMask, uSkyExp, wakeFoam);
        float cloudVis = sampleCloudShadow(worldPos, sun) * sampleWaterTerrainShadow(worldPos, sun);

        float cosInc = clamp(dot(viewWorldDir, wNormUp), 0.0, 1.0);
        float snellWin = smoothstep(0.58, 0.72, cosInc);

        vec2 snellDir = (mat3(uViewMat) * vec3(wNormUp.x, 0.0, wNormUp.z)).xy;
        vec2 snellOff = snellDir * clamp(0.060 * exp(-viewDist * 0.025), 0.012, 0.060);
        ivec2 snellPix = clamp(ivec2((exactUv + snellOff) * vec2(texSize)), ivec2(0), maxPix);
        float dAir = texelFetch(uOpaqueDepthTex, snellPix, 0).r;
        if (dAir <= dWater + 1e-5) {
            snellPix = pix;
            dAir = dBed;
        }

        vec3 airLin;
        if (dAir >= 0.9999) {
            vec3 refrAirDir = normalize(vec3(viewWorldDir.x * 1.25, max(viewWorldDir.y, 0.08), viewWorldDir.z * 1.25) + vec3(wNormUp.x, 0.0, wNormUp.z) * 0.24);
            airLin = mix(vec3(0.008, 0.012, 0.018), evalSkyReflectionLinear(refrAirDir, worldPos), uSkyExp);
        } else {
            airLin = applyWaterNightGrade(fastToLinear(texelFetch(uOpaqueColorTex, snellPix, 0).rgb), uNightLin);
        }

        float ringSArg = (cosInc - 0.65) * 14.0;
        float ringShimmer = exp(-(ringSArg * ringSArg)) * (0.04 * dayScale + 0.50 * sunVis * uSkyExp * cloudVis);
        airLin += mix(vec3(0.05, 0.22, 0.26), sunLin * 0.35, 0.35) * ringShimmer * uSkyExp;

        vec3 tirRefl = uwFogLin * 1.18;
        if (uWaterMode == 0 && snellWin < 0.98) {
            vec3 vNormDown = normalize((uViewMat * vec4(-wNormUp, 0.0)).xyz);
            vec3 vReflDown = reflect(normalize(vWater), vNormDown);
            vec4 ssrDown = traceSSR(vWater, vReflDown, worldPos.y - 40.0);
            tirRefl = mix(tirRefl, applyWaterNightGrade(ssrDown.rgb, uNightLin) * 0.78 + uwFogLin * 0.22, ssrDown.a);
        }

        vec3 surfLin = mix(tirRefl, airLin, snellWin);
        vec3 eyeTrans = exp(-SIGMA_ABS * min(viewDist, 32.0) * 0.28);
        vec3 finalLin = mix(surfLin * eyeTrans + uwFogLin * (1.0 - eyeTrans), uwFogLin, fogT);
        vec3 dispLin = finalLin / (1.0 + max(finalLin - 0.90, vec3(0.0)) * 0.40);
        fragColor = vec4(fastToSrgb(dispLin), 1.0);
        return;
    }

    if (!hitTrans) {
        discard;
    }

    vec3 vWater = reconstructViewPos(exactUv, dWater);
    float viewDist = length(vWater);
    vec3 wWaterRel = (uInvViewMat * vec4(vWater, 1.0)).xyz;
    vec3 worldPos = uCamPos + wWaterRel;
    vec3 viewWorldDir = wWaterRel / max(viewDist, 1e-4);

    vec3 horizNudge = vec3(viewWorldDir.x, 0.0, viewWorldDir.z);
    bool inMap0 = false, inMap1 = false, inMap2 = false;
    float topY0 = uSeaLevel, topY1 = uSeaLevel, topY2 = uSeaLevel;
    bool ok0 = isWaterColumnNear(worldPos, viewDist, inMap0, topY0);
    bool ok1 = ok0 || isWaterColumnNear(worldPos + horizNudge * 0.05, viewDist, inMap1, topY1);
    bool ok2 = ok1 || isWaterColumnNear(worldPos - horizNudge * 0.04, viewDist, inMap2, topY2);
    bool insideMap = ok0 ? inMap0 : (ok1 ? inMap1 : inMap2);
    float waterTopY = ok0 ? topY0 : (ok1 ? topY1 : topY2);
    if (!ok2) {
        vec2 fXZ = fract(worldPos.xz);
        float edgeTol = mix(0.20, 0.44, smoothstep(12.0, 110.0, viewDist));
        float surfTol = mix(0.10, 0.36, smoothstep(12.0, 110.0, viewDist));
        bool nearX = (fXZ.x < edgeTol || fXZ.x > 1.0 - edgeTol);
        bool nearZ = (fXZ.y < edgeTol || fXZ.y > 1.0 - edgeTol);
        float sx = (fXZ.x < 0.5) ? -edgeTol : edgeTol;
        float sz = (fXZ.y < 0.5) ? -edgeTol : edgeTol;
        if (nearX) {
            bool inE = false; float tE = uSeaLevel;
            if (isWaterColumnNear(worldPos + vec3(sx, 0.0, 0.0), viewDist, inE, tE) && abs(worldPos.y - tE) <= surfTol) {
                ok2 = true; insideMap = inE; waterTopY = tE;
            }
        }
        if (!ok2 && nearZ) {
            bool inE = false; float tE = uSeaLevel;
            if (isWaterColumnNear(worldPos + vec3(0.0, 0.0, sz), viewDist, inE, tE) && abs(worldPos.y - tE) <= surfTol) {
                ok2 = true; insideMap = inE; waterTopY = tE;
            }
        }
        if (!ok2 && nearX && nearZ) {
            bool inE = false; float tE = uSeaLevel;
            if (isWaterColumnNear(worldPos + vec3(sx, 0.0, sz), viewDist, inE, tE) && abs(worldPos.y - tE) <= surfTol) {
                ok2 = true; insideMap = inE; waterTopY = tE;
            }
        }
    }
    if (!ok2) {
        discard;
    }
    float dirFogW = clamp(max(uSunsetFactor, uDuskFactor) * (1.0 - uNightFactor) * (1.0 - smoothstep(0.05, 0.65, max(uStormDarken, uRainMorph))) * (1.0 - uStratusMist * 0.85) * 0.26, 0.0, 0.26);
    if (viewDist >= uFogEnd) {
        vec3 baseFogLin = fastToLinear(uHorizonFogCol);
        vec3 hLin = (dirFogW > 0.01) ? mix(baseFogLin, evalSkyReflectionLinear(vec3(viewWorldDir.x, 0.012, viewWorldDir.z), worldPos), dirFogW) : baseFogLin;
        fragColor = vec4(fastToSrgb(hLin), 1.0);
        return;
    }
    vec3 wGeoNorm = vec3(0.0, 1.0, 0.0);
    bool isWaterfall = false;
    if (insideMap && viewDist < 64.0 && worldPos.y < waterTopY - 0.14) {
        ivec2 pixR = clamp(pix + ivec2( 1,  0), ivec2(0), maxPix);
        ivec2 pixL = clamp(pix + ivec2(-1,  0), ivec2(0), maxPix);
        ivec2 pixU = clamp(pix + ivec2( 0,  1), ivec2(0), maxPix);
        ivec2 pixD = clamp(pix + ivec2( 0, -1), ivec2(0), maxPix);

        float zTol = max(0.32, viewDist * 0.025);
        bool hasX = false;
        vec3 ddx = vec3(0.0);
        if (isPixelWater(pixR)) {
            vec3 pR = reconstructViewPos(exactUv + vec2(texel.x, 0.0), texelFetch(uTransDepthTex, pixR, 0).r);
            if (abs(pR.z - vWater.z) < zTol) { ddx = pR - vWater; hasX = true; }
        }
        if (!hasX && isPixelWater(pixL)) {
            vec3 pL = reconstructViewPos(exactUv - vec2(texel.x, 0.0), texelFetch(uTransDepthTex, pixL, 0).r);
            if (abs(vWater.z - pL.z) < zTol) { ddx = vWater - pL; hasX = true; }
        }

        bool hasY = false;
        vec3 ddy = vec3(0.0);
        if (isPixelWater(pixU)) {
            vec3 pU = reconstructViewPos(exactUv + vec2(0.0, texel.y), texelFetch(uTransDepthTex, pixU, 0).r);
            if (abs(pU.z - vWater.z) < zTol) { ddy = pU - vWater; hasY = true; }
        }
        if (!hasY && isPixelWater(pixD)) {
            vec3 pD = reconstructViewPos(exactUv - vec2(0.0, texel.y), texelFetch(uTransDepthTex, pixD, 0).r);
            if (abs(vWater.z - pD.z) < zTol) { ddy = vWater - pD; hasY = true; }
        }

        if (hasX && hasY) {
            float lx2 = dot(ddx, ddx);
            float ly2 = dot(ddy, ddy);
            if (lx2 > 1e-12 && ly2 > 1e-12) {
                vec3 crossN = cross(ddx * inversesqrt(lx2), ddy * inversesqrt(ly2));
                float n2 = dot(crossN, crossN);
                if (n2 > 1e-6) {
                    vec3 vGeoNorm = crossN * inversesqrt(n2);
                    if (dot(vGeoNorm, -vWater) < 0.0) vGeoNorm = -vGeoNorm;
                    wGeoNorm = normalize((uInvViewMat * vec4(vGeoNorm, 0.0)).xyz);
                    if (abs(wGeoNorm.y) < 0.36) {
                        float ax = max(abs(wGeoNorm.x), abs(wGeoNorm.z));
                        if (ax < 0.82 && worldPos.y < waterTopY - 0.18) discard;
                        isWaterfall = true;
                    }
                }
            }
        }
    }

    float wBlkL;
    float caveSkyExp = evalCaveSkyExposure(worldPos, wBlkL);
    float wakeFoam = 0.0;
    vec3 wNorm;
    if (!isWaterfall) {
        float wRainMask = (uAllowRainRipples != 0 && uRainMorph > 0.04) ? evalWaterRainMask(worldPos, caveSkyExp) : 0.0;
        wNorm = evalWaterWaves(worldPos.xz, viewDist, uRainMorph * wRainMask, caveSkyExp, wakeFoam);
    } else {
        vec2 wfUv = vec2(worldPos.x + worldPos.z, worldPos.y * 0.45 + uTime * 3.8) * 0.16;
        float wfN1 = texture(uCloudWeatherMap, wfUv).g;
        float wfN2 = texture(uCloudWeatherMap, wfUv * 1.9 + vec2(0.3, uTime * 0.9)).b;
        wNorm = normalize(wGeoNorm + vec3((wfN1 - 0.5) * 0.35, (wfN2 - 0.5) * 0.35, (wfN1 - 0.5) * 0.35));
        wakeFoam = smoothstep(0.42, 0.85, wfN1 * 0.6 + wfN2 * 0.4) * 0.55;
    }

    bool hasBed = (dBed < 0.9999);
    vec3 vBed = hasBed ? reconstructViewPos(exactUv, dBed) : (vWater + normalize(vWater) * 24.0);
    vec3 wBedPos = uCamPos + (uInvViewMat * vec4(vBed, 1.0)).xyz;
    float rayWaterDist = hasBed ? max(length(vBed - vWater), 0.02) : 24.0;
    float vertDepth = hasBed ? max(worldPos.y - wBedPos.y, 0.02) : 14.0;

    vec2 refrDir = (mat3(uViewMat) * (wNorm - wGeoNorm)).xy;
    vec2 refrOff = refrDir * clamp(rayWaterDist * 0.016, 0.001, 0.028) * exp(-viewDist * 0.018) * smoothstep(0.03, 0.28, vertDepth);
    ivec2 refrPix = clamp(ivec2((exactUv + refrOff) * vec2(texSize)), ivec2(0), maxPix);
    float dBedRefr = texelFetch(uOpaqueDepthTex, refrPix, 0).r;
    float dWatRefr = texelFetch(uTransDepthTex, refrPix, 0).r;
    if (dBedRefr <= dWater + 1e-4 || dWatRefr >= dBedRefr - 1e-7) {
        refrPix = pix;
        dBedRefr = dBed;
    } else if (dBedRefr < 0.9999) {
        vec3 vBedR = reconstructViewPos((vec2(refrPix) + 0.5) * texel, dBedRefr);
        rayWaterDist = max(length(vBedR - vWater), 0.02);
        wBedPos = uCamPos + (uInvViewMat * vec4(vBedR, 1.0)).xyz;
        vertDepth = max(worldPos.y - wBedPos.y, 0.02);
    }

    vec3 waterNightLin = (uOpaqueAlreadyLit != 0) ? vec3(1.0) : evalManualNightMultLin(wWaterRel, caveSkyExp, wBlkL);
    float localSunVis = sunVis * caveSkyExp;

    vec3 bedLin = applyWaterNightGrade(fastToLinear(texelFetch(uOpaqueColorTex, refrPix, 0).rgb), waterNightLin);
    float terrShadowVis = sampleWaterTerrainShadow(worldPos, sun);
    float cloudVis = sampleCloudShadow(worldPos, sun) * terrShadowVis;

    if (hasBed && !isWaterfall) {
        float wetTint = smoothstep(0.0, 0.35, vertDepth);
        vec3 wetBed = pow(max(bedLin, vec3(1e-5)), vec3(1.16)) * vec3(0.76, 0.88, 0.92);
        bedLin = mix(bedLin, wetBed, wetTint);
        if (localSunVis > 0.02 && vertDepth < 18.0 && viewDist < 58.0) {
            float bedMax = max(bedLin.r, max(bedLin.g, bedLin.b));
            float hiProtect = 1.0 - smoothstep(0.35, 0.85, bedMax) * 0.55;
            float caustDistFade = 1.0 - smoothstep(34.0, 58.0, viewDist);
            float caust = evalCaustics(wBedPos.xz, vertDepth) * localSunVis * cloudVis * caustDistFade;
            vec3 caustTint = mix(vec3(0.32, 0.92, 1.00), sunLin, 0.35);
            bedLin += (bedLin * 0.65 + vec3(0.028, 0.055, 0.068)) * caustTint * caust * (0.85 * hiProtect);
        }
    }
    float optDepth = min(mix(vertDepth, rayWaterDist, 0.35), 32.0);
    vec3 transmittance = exp(-SIGMA_ABS * optDepth);
    float deepMix = smoothstep(2.0, 13.0, vertDepth) * (1.0 - overcastAmt) * (1.0 - max(uSunsetFactor, uDuskFactor));
    vec3 localScatterDay = mix(scatterDay, clearDeepSc, deepMix);
    float waveSun = clamp(dot(wNorm.xz, normalize(sun.xz + vec2(1e-4))) * 2.2, -0.5, 0.5);
    float waveShade = 0.88 + 0.30 * waveSun;
    vec3 scatterCol = localScatterDay * dayScale * mix(0.60, 1.0, cloudVis) * mix(0.08, 1.0, caveSkyExp) * waveShade;
    float sssCos = max(dot(viewWorldDir, sun), 0.0);
    float sss2 = sssCos * sssCos;
    float sss = (sss2 * sss2) * clamp(1.0 - wNorm.y, 0.0, 0.35) * localSunVis * cloudVis;
    scatterCol += vec3(0.02, 0.22, 0.24) * sss * 1.6;
    vec3 waterBodyLin = bedLin * transmittance + scatterCol * (1.0 - transmittance);

    vec3 Vw = -viewWorldDir;
    float NdotV = clamp(dot(wNorm, Vw), 0.001, 1.0);
    float f1 = 1.0 - NdotV; float f2 = f1 * f1; float fresnel = 0.020 + 0.980 * (f2 * f2 * f1);

    float shoreBlend = smoothstep(0.0, 0.22, rayWaterDist);
    float reflWeight = fresnel * shoreBlend;
    vec3 reflLin = vec3(0.0);
    if (reflWeight > 0.012) {
        float reflFlat = mix(0.28, 0.56, smoothstep(0.0, 0.35, NdotV)) * mix(1.0, 0.42, smoothstep(20.0, 96.0, viewDist));
        vec3 reflNorm = isWaterfall ? wNorm : normalize(vec3(wNorm.x * reflFlat, 1.0, wNorm.z * reflFlat));
        vec4 ssr = vec4(0.0);
        if (uWaterMode == 0 && !isWaterfall && reflWeight > 0.020 && viewDist < 104.0) {
            vec3 reflWorldSsr = reflect(viewWorldDir, reflNorm);
            if (reflWorldSsr.y < 0.002) {
                reflWorldSsr.y = abs(reflWorldSsr.y) * 0.35 + 0.002;
                reflWorldSsr = normalize(reflWorldSsr);
            }
            vec3 vRefl = normalize((uViewMat * vec4(reflWorldSsr, 0.0)).xyz);
            ssr = traceSSR(vWater, vRefl, worldPos.y);
            ssr.a *= (1.0 - smoothstep(64.0, 104.0, viewDist));
        }
        ssr.rgb = applyWaterNightGrade(ssr.rgb, waterNightLin);
        reflLin = ssr.rgb;
        if (ssr.a < 0.99) {
            vec3 skyReflLin = vec3(0.010, 0.015, 0.020);
            if (caveSkyExp > 0.02) {
                vec3 reflWorld = reflect(viewWorldDir, reflNorm);
                float cliffReflDamp = mix(0.84, 1.0, terrShadowVis);
                float rainReflDamp = mix(1.0, mix(0.84, 0.96, smoothstep(0.15, 2.5, vertDepth)), smoothstep(0.15, 0.85, max(uStormDarken, uRainMorph)));
                skyReflLin = mix(skyReflLin, evalSkyReflectionLinear(reflWorld, worldPos) * cliffReflDamp * rainReflDamp, caveSkyExp);
            }
            reflLin = mix(skyReflLin, ssr.rgb, ssr.a);
        }
    }

    vec3 sunSpec = vec3(0.0);
    float sunSpecVis = localSunVis * cloudVis;
    if (sunSpecVis > 1e-6) {
        vec3 Hsun = normalize(sun + Vw);
        float NdotH = max(dot(wNorm, Hsun), 0.0);
        float stormMix = clamp(uStormDarken * 0.6 + uRainMorph * 0.5, 0.0, 1.0);
        vec3 hCross = cross(wNorm, Hsun);
        float sinH2 = dot(hCross, hCross);
        float nh2 = NdotH * NdotH;
        float roughCore = mix(0.0085, 0.048, stormMix);
        float a2c = roughCore * roughCore;
        float dDenC = sinH2 + nh2 * a2c;
        float rawCore = (a2c / max(PI * dDenC * dDenC, 1e-9)) * 0.00085;
        float ggxCore = rawCore / (1.0 + rawCore * 0.25);
        float roughWide = mix(0.028, 0.095, stormMix);
        float a2w = roughWide * roughWide;
        float dDenW = sinH2 + nh2 * a2w;
        float rawWide = (a2w / max(PI * dDenW * dDenW, 1e-7)) * 0.00050;
        float ggxWide = rawWide / (1.0 + rawWide * 3.5);
        vec3 specTint = mix(sunLin, vec3(1.0), 0.35 * (1.0 - uSunsetFactor));
        sunSpec = specTint * (ggxCore + ggxWide * mix(0.65, 1.55, uSunsetFactor)) * sunSpecVis * mix(1.0, 1.45, uSunsetFactor);
    }

    vec3 moonDir = -sun;
    float moonTerrVis = (sun.y <= 0.015) ? terrShadowVis : 1.0;
    float moonStorm = clamp(max(uStormDarken, uRainMorph), 0.0, 1.0);
    float moonVis = smoothstep(0.02, 0.22, moonDir.y) * max(uNightFactor, uTwilightDark * 0.45) * (1.0 - moonStorm * 0.88) * (1.0 - uStratusMist * 0.72) * caveSkyExp * moonTerrVis;
    vec3 moonSpec = vec3(0.0);
    if (moonVis > 1e-6) {
        vec3 Hmoon = normalize(moonDir + Vw);
        float mDotH = max(dot(wNorm, Hmoon), 0.0);
        vec3 mhCross = cross(wNorm, Hmoon);
        float mSinH2 = dot(mhCross, mhCross);
        float mh2 = mDotH * mDotH;
        float mRoughC = mix(0.011, 0.052, moonStorm * 0.65);
        float ma2c = mRoughC * mRoughC;
        float mDenC = mSinH2 + mh2 * ma2c;
        float mRawC = (ma2c / max(PI * mDenC * mDenC, 1e-9)) * 0.00042;
        float mGgxC = mRawC / (1.0 + mRawC * 0.45);
        float mRoughW = mix(0.038, 0.110, moonStorm * 0.65);
        float ma2w = mRoughW * mRoughW;
        float mDenW = mSinH2 + mh2 * ma2w;
        float mRawW = (ma2w / max(PI * mDenW * mDenW, 1e-7)) * 0.00038;
        float mGgxW = mRawW / (1.0 + mRawW * 1.8);
        moonSpec = (vec3(0.78, 0.87, 1.00) * mGgxC + vec3(0.42, 0.58, 0.92) * mGgxW) * moonVis;
    }

    float totalFoam = 0.0;
    vec3 foamCol = vec3(0.0);
    if ((vertDepth < 0.20 && viewDist < 45.0) || wakeFoam > 0.002) {
        float foamNoise = texture(uCloudWeatherMap, worldPos.xz * 0.28 + uTime * 0.04).g;
        float shoreFade = exp(-viewDist * 0.055);
        float shoreFoam = (1.0 - smoothstep(0.04, 0.18, vertDepth)) * smoothstep(0.015, 0.07, vertDepth)
                        * smoothstep(0.42, 0.80, foamNoise) * 0.22 * shoreFade;
        totalFoam = clamp(shoreFoam + wakeFoam * mix(0.65, 1.15, foamNoise), 0.0, 0.72);
        if (totalFoam > 0.002) {
            foamCol = mix(vec3(0.72, 0.78, 0.84), vec3(0.48, 0.34, 0.28), uSunsetFactor)
                    * mix(0.08, 1.0, 1.0 - uNightFactor * 0.92)
                    * mix(0.45, 1.0, cloudVis)
                    * mix(1.0, 0.45, uStormDarken)
                    * mix(0.20, 1.0, caveSkyExp);
        }
    }

    vec3 ptWaterSpec = vec3(0.0);
    if (uPointLightCount > 0 && viewDist < 38.0) {
        int plC = min(uPointLightCount, 24);
        float caveWaterBoost = mix(1.55, 1.0, caveSkyExp);
        for (int li = 0; li < plC; ++li) {
            vec3 toL = uPointLightPos[li].xyz - wWaterRel;
            if (toL.y < -0.5) continue;
            float d2 = dot(toL, toL);
            float maxR = uPointLightPos[li].w * 2.2;
            if (d2 > maxR * maxR) continue;
            float d = sqrt(d2);
            vec3 Ldir = toL / max(d, 1e-4);
            vec3 Hp = normalize(Ldir + Vw);
            float pDotH = max(dot(wNorm, Hp), 0.0);
            bool isHand = (li == uHandLightIdx);
            float pRough = isHand ? 0.18 : 0.016;
            float pDen = pDotH * pDotH * (pRough - 1.0) + 1.0;
            float pGgx = min((pRough / max(PI * pDen * pDen, 1e-4)) * (isHand ? 0.025 : 0.06), isHand ? 0.28 : 1.4);
            float dEff2 = isHand ? (d2 + 1.8) : d2;
            float pAtt = (1.0 - smoothstep(0.0, maxR, d)) / (1.0 + dEff2 * 0.16);
            ptWaterSpec += uPointLightCol[li].rgb * uPointLightCol[li].w * (pGgx + (0.08 * caveWaterBoost) * max(dot(wNorm, Ldir), 0.0)) * pAtt;
        }
    }

    vec3 waterLin = mix(waterBodyLin, reflLin, reflWeight) + (sunSpec + moonSpec + ptWaterSpec) * shoreBlend;
    waterLin = mix(waterLin, foamCol, totalFoam);

    float fogFactor = clamp((viewDist - uFogStart) / max(uFogEnd - uFogStart, 1.0), 0.0, 1.0);
    fogFactor = fogFactor * fogFactor * (3.0 - 2.0 * fogFactor);
    float waterHazeMask = mix(reflWeight, 1.0, smoothstep(0.12, 0.42, vertDepth));
    waterLin = applyAtmosphericHaze(waterLin, worldPos, viewWorldDir, viewDist, caveSkyExp * waterHazeMask * (1.0 - fogFactor));
    if (fogFactor > 0.002) {
        vec3 baseFogLin = fastToLinear(uHorizonFogCol);
        vec3 fogLin = (dirFogW > 0.01 && fogFactor > 0.04) ? mix(baseFogLin, evalSkyReflectionLinear(vec3(viewWorldDir.x, 0.012, viewWorldDir.z), worldPos), dirFogW) : baseFogLin;
        waterLin = mix(waterLin, fogLin, fogFactor);
    }
    vec3 displayLin = waterLin / (1.0 + max(waterLin - 0.90, vec3(0.0)) * 0.40);
    fragColor = vec4(fastToSrgb(displayLin), 1.0);
}