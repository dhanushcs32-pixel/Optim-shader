#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uPrevGiTex;
uniform sampler2D uWorldHeightmap;

uniform mat4 uProj;
uniform mat4 uInvViewMat;
uniform mat4 uPrevViewProj;
uniform mat4 uInvProj;

uniform vec3 uCamPos;
uniform vec3 uPrevCamPos;

uniform vec3 uSkyZenith;
uniform vec3 uSkyHorizon;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;

uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uHeightOriginUv;
uniform vec2 uFullInvRes;
uniform int uFrameIndex;
uniform int uHasPrevFrame;
uniform int uIsNether;
uniform int uIsEnd;
uniform vec3 uNetherFogCol;

#include "common/math.glsl"
#include "common/depth.glsl"
const float TWO_PI = 6.28318530;

void buildBasis(vec3 n, out vec3 t, out vec3 b) {
    vec3 up = (abs(n.y) < 0.92) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    t = normalize(cross(up, n));
    b = cross(n, t);
}

void main() {
    ivec2 fullSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    ivec2 fullPix  = clamp(ivec2(vUv * vec2(fullSize)), ivec2(0), maxPix);
    vec2  exactUv  = (vec2(fullPix) + 0.5) * uFullInvRes;

    float depth = texelFetch(uOpaqueDepthTex, fullPix, 0).r;
    if (depth >= 0.9999) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = -vPos.z;
    float rayDist = length(vPos);
    float depthPack = sqrt(clamp(rayDist / 256.0, 0.0, 1.0));
    if (rayDist > 110.0) {
        fragColor = vec4(0.0, 0.0, 0.0, depthPack);
        return;
    }

    vec3 vNorm = reconstructViewNormal(uOpaqueDepthTex, fullPix, maxPix, exactUv, uFullInvRes, vPos);

    vec3 worldPos = uCamPos + (uInvViewMat * vec4(vPos, 1.0)).xyz;

    float outdoorMask = 1.0;
    if (uIsNether == 0 && uIsEnd == 0) {
        vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);
        vec2 hmNudgeXZ = wNorm.xz * (0.28 * (1.0 - abs(wNorm.y)));
        vec2 hmRel = (worldPos.xz + hmNudgeXZ - uHeightCenterXZ) / uHeightSpan;
        if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
            vec4 hm = textureLod(uWorldHeightmap, (hmRel + 0.5) + uHeightOriginUv, 0.0);
            if (hm.r > -500.0) {
                outdoorMask = smoothstep(hm.r - 1.35, hm.r - 0.25, worldPos.y);
                if (hm.a > 1.5 && worldPos.y <= hm.r + 0.50) {
                    outdoorMask = max(outdoorMask, smoothstep(hm.r - 36.0, hm.r - 12.0, worldPos.y));
                }
            }
        }
    }

    float phiBase = ignHash(gl_FragCoord.xy + vec2(float(uFrameIndex & 15) * 19.37, float((uFrameIndex >> 2) & 15) * 11.73)) * TWO_PI;
    vec3 vT, vB;
    buildBasis(vNorm, vT, vB);

    vec3 skyFill;
    if (uIsNether != 0) {
        vec3 nFogLin = pow(max(uNetherFogCol, vec3(1e-6)), vec3(2.2));
        skyFill = nFogLin * 0.72 + vec3(0.042, 0.014, 0.008);
    } else if (uIsEnd != 0) {
        skyFill = vec3(0.005, 0.008, 0.016);
    } else {
        vec3 baseSkyLin = pow(max(mix(uSkyHorizon, uSkyZenith, 0.42), vec3(1e-6)), vec3(2.2));
        vec3 goldenSky = vec3(0.54, 0.34, 0.22);
        vec3 duskSky = vec3(0.36, 0.22, 0.38) * mix(1.0, 0.45, uTwilightDark);
        skyFill = mix(baseSkyLin, goldenSky, uSunsetFactor * 0.56);
        skyFill = mix(skyFill, duskSky, uDuskFactor * 0.58);
        skyFill        *= mix(1.0, 0.35, uStormDarken) * mix(1.0, 0.025, max(uNightFactor, uTwilightDark * 0.65)) * outdoorMask;
    }

    vec2 fullSizeF = vec2(fullSize);
    vec3 giAccum = vec3(0.0);
    float rayBias = 0.08 + viewDist * 0.008;
    vec3 origin = vPos + vNorm * rayBias;
    vec3 invViewRow1 = vec3(uInvViewMat[0][1], uInvViewMat[1][1], uInvViewMat[2][1]);

    // Project ray origin ONCE for all 4 rays in UV-weighted homogeneous clip space
    vec4 c0 = uProj * vec4(origin, 1.0);
    vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);

    float cPhi = cos(phiBase), sPhi = sin(phiBase);
    const vec2 rot90[4] = vec2[4](vec2(1.0, 0.0), vec2(0.0, 1.0), vec2(-1.0, 0.0), vec2(0.0, -1.0));
    const float baseStepT[4] = float[4](0.65, 1.75, 4.4, 10.8);

    for (int r = 0; r < 4; ++r) {
        float cAz = cPhi * rot90[r].x - sPhi * rot90[r].y;
        float sAz = sPhi * rot90[r].x + cPhi * rot90[r].y;
        float elevCos = ((r & 1) == 0) ? 0.58 : 0.84;
        float elevSin = ((r & 1) == 0) ? 0.814616 : 0.542586;
        vec3 rayDir = vT * (cAz * elevSin) + vB * (sAz * elevSin) + vNorm * elevCos;

        vec4 cd = uProj * vec4(rayDir, 0.0);
        vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);

        bool hit = false;
        vec3 rayRad = vec3(0.0);

        for (int s = 0; s < 4; ++s) {
            float stepT = baseStepT[s] * (0.78 + 0.44 * fract(phiBase * 0.3183 + float(r) * 0.27 + float(s) * 0.19));
            vec3 q = q0 + qd * stepT;
            if (q.z <= 0.10) break;

            vec2 suv = q.xy / q.z;
            if (any(lessThan(suv, vec2(0.004))) || any(greaterThan(suv, vec2(0.996)))) break;

            ivec2 spix = clamp(ivec2(suv * fullSizeF), ivec2(0), maxPix);
            float sceneD = texelFetch(uOpaqueDepthTex, spix, 0).r;
            if (sceneD >= 0.9999) continue;

            float delta = q.z - linearDist(sceneD);
            float maxThick = 0.45 + stepT * 0.24;

            if (delta > 0.05 && delta < maxThick) {
                    vec3 hitSrgb = texelFetch(uOpaqueColorTex, spix, 0).rgb;
                    vec3 hitLin = hitSrgb * hitSrgb;
                float luma = dot(hitLin, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(hitLin.r, max(hitLin.g, hitLin.b));
                float minC = min(hitLin.r, min(hitLin.g, hitLin.b));
                float sat = (maxC - minC) / max(maxC, 1e-4);
                float emissiveBoost = 1.0 + ((uIsNether != 0 || uIsEnd != 0) ? (smoothstep(0.45, 0.88, luma) * smoothstep(0.25, 0.62, sat) * 1.85) : (smoothstep(0.84, 0.98, luma) * smoothstep(0.36, 0.65, sat) * smoothstep(0.18, 0.42, hitLin.r - hitLin.g) * 1.45));
                float atten = 1.0 / (1.0 + stepT * 0.16);
                rayRad = hitLin * emissiveBoost * atten;
                hit = true;
                break;
            }
        }

        if (!hit) {
            float skyVis = smoothstep(-0.15, 0.35, dot(invViewRow1, rayDir));
            rayRad = skyFill * (0.45 + 0.55 * skyVis);
        }
        giAccum += rayRad;
    }

    vec3 currGI = (giAccum * 0.25) * (1.0 - smoothstep(62.0, 110.0, rayDist));

    vec3 finalGI = currGI;
    if (uHasPrevFrame != 0) {
        vec4 prevClip = uPrevViewProj * vec4(worldPos - uPrevCamPos, 1.0);
        if (prevClip.w > 0.05) {
            vec2 prevUv = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
            if (all(greaterThan(prevUv, vec2(0.004))) && all(lessThan(prevUv, vec2(0.996)))) {
                vec4 prevSample = texture(uPrevGiTex, prevUv);
                float prevDist = prevSample.a * prevSample.a * 256.0;
                float prevRayDist = length(worldPos - uPrevCamPos);
                float relErr = abs(prevDist - prevRayDist) / max(prevRayDist, 1.0);
                if (relErr < 0.08 && prevSample.a < 0.995) {
                    finalGI = mix(prevSample.rgb, currGI, 0.13);
                }
            }
        }
    }

    fragColor = vec4(clamp(finalGI, vec3(0.0), vec3(2.5)), depthPack);
}