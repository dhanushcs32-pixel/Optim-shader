#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uWorldHeightmap;

uniform mat4 uProj;
uniform mat4 uInvProj;
uniform mat4 uInvViewMat;
uniform vec2 uDepthLin;
uniform vec2 uFullInvRes;
uniform vec2 uHalfInvRes;
uniform vec3 uCamPos;
uniform float uTime;

uniform float uSunsetFactor;
uniform float uTwilightDark;
uniform float uNightFactor;
uniform float uManualSpectrum;
uniform float uMcVanillaNight;
uniform float uFogStart;
uniform float uFogEnd;
uniform int uIsNether;
uniform int uIsEnd;

uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uHeightOriginUv;

uniform int uPointLightCount;
uniform int uHandLightIdx;
uniform vec4 uLightBounds;
uniform vec4 uPointLightPos[24];
uniform vec4 uPointLightViewPos[24];
uniform vec4 uPointLightCol[24];

#include "common/math.glsl"
#include "common/depth.glsl"

float tracePointLightShadow(vec3 vPos, vec3 vNorm, vec3 vLightPos, float lightDist, float facing, float viewDist, float jitter, float clearance) {
    float effClear = clearance + 0.22;
    float distGate = smoothstep(effClear + 0.15, effClear + 0.85, lightDist);
    if (distGate <= 0.005 || viewDist > 56.0) return 1.0;
    vec3 rayStart = vPos + vNorm * (0.072 + viewDist * 0.005);
    vec3 rayVec = vLightPos - rayStart;
    float rayLen = length(rayVec);
    if (rayLen <= effClear + 0.12) return 1.0;
    float maxFrac = clamp(1.0 - effClear / rayLen, 0.04, 0.88);
    vec4 c0 = uProj * vec4(rayStart, 1.0);
    vec4 cd = uProj * vec4(rayVec, 0.0);
    vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);
    vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);
    float minDelta = 0.095 + viewDist * 0.006 + (1.0 - facing) * 0.085;
    float maxThick = 0.62 + rayLen * 0.068;
    float selfRad = (clearance > 0.65) ? 0.92 : 0.82;
    float selfRad2 = selfRad * selfRad;
    float occ = 0.0;
    int steps = (viewDist > 12.0 || lightDist > 7.5) ? 4 : 6;
    float invSteps = 1.0 / float(steps);
    for (int i = 0; i < steps; ++i) {
        float f = ((float(i) + 0.36 + 0.40 * jitter) * invSteps) * maxFrac;
        vec3 q = q0 + qd * f;
        if (q.z <= 0.08) break;
        vec2 suv = q.xy / q.z;
        if (any(lessThan(suv, vec2(0.003))) || any(greaterThan(suv, vec2(0.997)))) break;
        float sceneD = textureLod(uOpaqueDepthTex, suv, 0.0).r;
        if (sceneD >= 0.9999) continue;
        float delta = q.z - linearDist(sceneD);
        if (delta > minDelta && delta < maxThick) {
            vec3 hitV = reconstructViewPos(suv, sceneD);
            vec3 dSelf = hitV - vLightPos;
            if (dot(dSelf, dSelf) < selfRad2) continue;
            float edge = smoothstep(0.0, 0.06, min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y)));
            float pen = smoothstep(minDelta, minDelta + 0.16, delta) * (1.0 - smoothstep(maxThick * 0.48, maxThick, delta));
            occ = max(occ, pen * edge);
            if (occ > 0.95) break;
        }
    }
    return 1.0 - occ * distGate * (1.0 - smoothstep(36.0, 56.0, viewDist));
}

void main() {
    vec2 pad = uHalfInvRes * 2.0;
    if (uPointLightCount <= 0
        || vUv.x < uLightBounds.x - pad.x || vUv.x > uLightBounds.z + pad.x
        || vUv.y < uLightBounds.y - pad.y || vUv.y > uLightBounds.w + pad.y) {
        fragColor = vec4(0.0);
        return;
    }

    ivec2 fullSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    ivec2 fullPix  = clamp(ivec2(vUv * vec2(fullSize)), ivec2(0), maxPix);
    vec2  exactUv  = (vec2(fullPix) + 0.5) * uFullInvRes;

    float depth = texelFetch(uOpaqueDepthTex, fullPix, 0).r;
    if (depth >= 0.9999) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = length(vPos);
    bool isNether = (uIsNether != 0);
    bool isEnd    = (uIsEnd != 0);
    bool isOverworld = (!isNether && !isEnd);
    float maxViewDist = (isNether || isEnd) ? 58.0 : 42.0;
    if (viewDist >= maxViewDist) {
        fragColor = vec4(0.0);
        return;
    }

    float fogFactor = clamp((viewDist - uFogStart) / max(uFogEnd - uFogStart, 1.0), 0.0, 1.0);
    fogFactor = fogFactor * fogFactor * (3.0 - 2.0 * fogFactor);
    float effectFade = 1.0 - fogFactor;
    if (isOverworld && effectFade <= 0.01) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 wPosRel = (uInvViewMat * vec4(vPos, 1.0)).xyz;
    int lCount = min(uPointLightCount, 24);
    bool anyLightNear = false;
    for (int li = 0; li < lCount; ++li) {
        vec3 dPre = uPointLightPos[li].xyz - wPosRel;
        float rPre = uPointLightPos[li].w * 1.55;
        if (dot(dPre, dPre) < rPre * rPre) { anyLightNear = true; break; }
    }
    if (!anyLightNear) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 wPos = uCamPos + wPosRel;
    float outdoorMask = 1.0;
    if (isOverworld) {
        vec2 hmRel = (wPos.xz - uHeightCenterXZ) / uHeightSpan;
        if (abs(hmRel.x) < 0.475 && abs(hmRel.y) < 0.475) {
            vec2 hmUv = (hmRel + 0.5) + uHeightOriginUv;
            vec4 hm = textureLod(uWorldHeightmap, hmUv, 0.0);
            if (hm.r > -1500.0) {
                bool centerWater = (hm.a > 1.5 && wPos.y <= hm.r + 0.50);
                float effHmR = hm.r;
                if (!centerWater && effHmR > wPos.y + 0.25) {
                    float vHL = length(wPosRel.xz);
                    if (vHL > 0.18 * viewDist) {
                        vec2 hmRelN = (wPos.xz - (wPosRel.xz / vHL) * 0.26 - uHeightCenterXZ) / uHeightSpan;
                        if (abs(hmRelN.x) < 0.475 && abs(hmRelN.y) < 0.475) {
                            float hmNR = textureLod(uWorldHeightmap, (hmRelN + 0.5) + uHeightOriginUv, 0.0).r;
                            if (hmNR > -1500.0) effHmR = min(effHmR, hmNR);
                        }
                    }
                }
                float e0 = smoothstep(effHmR - 1.35, effHmR - 0.25, wPos.y);
                if (centerWater) {
                    e0 = max(e0, smoothstep(hm.r - 36.0, hm.r - 12.0, wPos.y));
                }
                float expSum = e0 * 0.36;
                float wSum = 0.36;
                float stUv = 1.25 / max(uHeightSpan, 1.0);
                const vec2 hOffs[4] = vec2[4](vec2(1.0, 0.0), vec2(-1.0, 0.0), vec2(0.0, 1.0), vec2(0.0, -1.0));
                for (int i = 0; i < 4; ++i) {
                    vec4 hn = textureLod(uWorldHeightmap, hmUv + hOffs[i] * stUv, 0.0);
                    if (hn.r <= -1500.0) continue;
                    if (centerWater && hn.a <= 1.5) continue;
                    float ei = smoothstep(hn.r - 1.35, hn.r - 0.25, wPos.y);
                    if (hn.a > 1.5 && wPos.y <= hn.r + 0.50) {
                        ei = max(ei, smoothstep(hn.r - 36.0, hn.r - 12.0, wPos.y));
                    }
                    expSum += ei * 0.16;
                    wSum += 0.16;
                }
                outdoorMask = expSum / wSum;
            }
        }
    }

    float nightVis = (isNether || isEnd)
        ? 0.90
        : max(max(uNightFactor, uTwilightDark * 0.85), max(uMcVanillaNight * (1.0 - uManualSpectrum), max(uSunsetFactor * 0.45, 1.0 - outdoorMask)));
    float lightScale = mix(0.18, 1.0, nightVis) * ((isNether || isEnd) ? (1.0 - smoothstep(46.0, 62.0, viewDist)) : effectFade);
    if (lightScale <= 0.02) {
        fragColor = vec4(0.0);
        return;
    }

    vec3 vNorm = reconstructViewNormal(uOpaqueDepthTex, fullPix, maxPix, exactUv, uFullInvRes, vPos);
    vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);

    vec3 ptDirect = vec3(0.0);
    float vanillaBlocked = 0.0;
    float jitL = ignHash(gl_FragCoord.xy);
    int shadowTraces = 0;

    for (int li = 0; li < lCount; ++li) {
        vec3 L = uPointLightPos[li].xyz;
        float rad = uPointLightPos[li].w;
        float maxR = rad * 1.55;
        vec3 toL = L - wPosRel;
        float d2 = dot(toL, toL);
        if (d2 >= maxR * maxR) continue;

        float d = sqrt(d2);
        vec3 Ldir = toL / max(d, 1e-4);
        float clearance = clamp(uPointLightViewPos[li].w, 0.36, 1.05);
        bool isHand = (li == uHandLightIdx);
        bool isFullBlock = (clearance > 0.65);
        float dEff = max(d, isHand ? 1.05 : (isFullBlock ? 0.62 : 0.36));
        float atten = (1.0 - smoothstep(0.0, maxR, d)) / (1.0 + dEff * dEff * 0.26);

        vec3 lCol = uPointLightCol[li].rgb * uPointLightCol[li].w;
        if (isNether && lCol.r > lCol.b * 1.15) {
            vec3 wL = L + uCamPos;
            float flk = 0.91 + 0.09 * sin(uTime * 6.8 + wL.x * 0.37 + wL.z * 0.29 + wL.y * 0.19);
            lCol *= flk;
        }

        float housingMask = (!isHand && !isFullBlock) ? (1.0 - smoothstep(0.18, 0.30, d)) : 0.0;
        float ndotl = dot(wNorm, Ldir);
        float facing = max(ndotl, 0.0);
        float wrapFace = smoothstep(-0.42, 0.52, ndotl) * (isFullBlock ? 0.52 : 0.34);
        float surfFacing = isHand ? (0.32 + 0.68 * facing) : max(facing, wrapFace);

        float shVis = 1.0;
        if (!isHand && surfFacing > 0.02 && atten * surfFacing > 0.028) {
            if (shadowTraces < 2) {
                shVis = tracePointLightShadow(vPos, vNorm, uPointLightViewPos[li].xyz, d, max(facing, 0.18), viewDist, jitL, clearance);
                shadowTraces++;
            } else {
                shVis = 0.72;
            }
        } else if (!isHand && surfFacing <= 0.02) {
            shVis = 0.35;
        }

        float caveBounce = isOverworld ? ((1.0 - outdoorMask) * 0.22 * exp(-d * 0.24) * (0.45 + 0.55 * shVis)) : 0.0;
        float wrapAmb = (isFullBlock ? 0.095 : 0.110) * exp(-d * 0.28) * (0.42 + 0.58 * shVis) + caveBounce;
        float directTerm = surfFacing * mix(0.10, 1.0, shVis) * (isFullBlock ? 1.55 : 1.38) + wrapAmb;
        ptDirect += lCol * mix(atten * directTerm, 0.45, housingMask);

        if (!isHand) {
            float proxStart = isFullBlock ? (clearance + 0.75) : 1.60;
            float prox = (1.0 - smoothstep(proxStart, maxR * 0.90, d)) * smoothstep(proxStart - 0.15, proxStart + 0.55, d);
            float wallOcc = (1.0 - shVis) * smoothstep(-0.15, 0.20, ndotl);
            float backShade = (1.0 - smoothstep(-0.20, 0.20, ndotl)) * ((isOverworld && outdoorMask < 0.5) ? 0.12 : 0.32);
            float shadowCarve = prox * max(wallOcc, backShade) * (1.0 - housingMask);
            vanillaBlocked = max(vanillaBlocked, shadowCarve);
        }
    }

    fragColor = vec4(max(ptDirect * lightScale, vec3(0.0)), clamp(vanillaBlocked, 0.0, 1.0));
}