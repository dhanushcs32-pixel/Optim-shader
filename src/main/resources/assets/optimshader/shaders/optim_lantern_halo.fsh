#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSceneDepthTex;

uniform mat4 uInvProj;
uniform vec2 uDepthLin;
uniform vec2 uFullInvRes;
uniform vec2 uHalfInvRes;
uniform float uNightFactor;
uniform float uTwilightDark;
uniform float uRainMorph;
uniform float uHazeDensity;
uniform int uIsNether;
uniform int uIsEnd;

uniform int  uPointLightCount;
uniform vec4 uLightBounds;
uniform vec4 uPointLightViewPos[24];
uniform vec4 uPointLightCol[24];
uniform vec4 uPointLightScreen[24];

#include "common/math.glsl"
#include "common/depth.glsl"

void main() {
    vec2 pad = uHalfInvRes * 2.0;
    if (uPointLightCount <= 0
        || vUv.x < uLightBounds.x - pad.x || vUv.x > uLightBounds.z + pad.x
        || vUv.y < uLightBounds.y - pad.y || vUv.y > uLightBounds.w + pad.y) {
        fragColor = vec4(0.0);
        return;
    }

    float depth = textureLod(uSceneDepthTex, vUv, 0.0).r;
    bool hasGeom = (depth < 0.99975);
    vec3 vPos = reconstructViewPos(vUv, min(depth, 0.9999));
    float vLen2 = max(dot(vPos, vPos), 1e-8);
    float invVLen = inversesqrt(vLen2);
    float sceneDist = hasGeom ? (vLen2 * invVLen) : 96.0;
    vec3 rd = vPos * invVLen;

    float darkBoost = (uIsNether != 0) ? 0.90 : ((uIsEnd != 0) ? 0.86 : mix(0.32, 0.96, max(uNightFactor, max(uTwilightDark * 0.80, uRainMorph * 0.55))));
    float airFactor = (uIsNether != 0) ? 0.96 : ((uIsEnd != 0) ? 0.0 : (0.68 + 0.48 * clamp(uHazeDensity, 0.0, 1.0)));
    float maxRange = (uIsNether != 0 || uIsEnd != 0) ? 54.0 : 34.0;
    int count = min(uPointLightCount, 24);

    vec3 lanternHaze = vec3(0.0);
    for (int i = 0; i < count; ++i) {
        vec3 L = uPointLightViewPos[i].xyz;
        float rad = uPointLightViewPos[i].w;
        float haloRad = (rad > 16.0) ? min(rad * 0.35, 9.0) : min(rad * 0.52, 2.85);
        float tProj = dot(L, rd);
        if (tProj < -haloRad) continue;

        float lightDist2 = dot(L, L);
        float dPerp2 = max(lightDist2 - tProj * tProj, 0.0);
        float haloRad2 = haloRad * haloRad;
        if (dPerp2 >= haloRad2) continue;

        float lightDist = sqrt(lightDist2);
        float distFade = 1.0 - smoothstep(maxRange * 0.38, max(maxRange, 1e-3), lightDist);
        if (distFade <= 0.005) continue;

        float frontWallGate = smoothstep(tProj - 0.85, tProj - 0.06, sceneDist);
        if (frontWallGate <= 0.01) continue;

        float centerVis = 1.0;
        vec4 lScr = uPointLightScreen[i];
        if (lScr.x > 0.005 && lScr.x < 0.995 && lScr.y > 0.005 && lScr.y < 0.995 && lScr.z > 0.20) {
            vec2 o = uFullInvRes * 4.5;
            float d0 = linearDist(textureLod(uSceneDepthTex, lScr.xy, 0.0).r);
            float d1 = linearDist(textureLod(uSceneDepthTex, clamp(lScr.xy + vec2(o.x, 0.0), vec2(0.002), vec2(0.998)), 0.0).r);
            float d2 = linearDist(textureLod(uSceneDepthTex, clamp(lScr.xy - vec2(o.x, 0.0), vec2(0.002), vec2(0.998)), 0.0).r);
            float d3 = linearDist(textureLod(uSceneDepthTex, clamp(lScr.xy + vec2(0.0, o.y), vec2(0.002), vec2(0.998)), 0.0).r);
            float d4 = linearDist(textureLod(uSceneDepthTex, clamp(lScr.xy - vec2(0.0, o.y), vec2(0.002), vec2(0.998)), 0.0).r);
            float maxOpenZ = max(d0, max(max(d1, d2), max(d3, d4)));
            float rawVis = smoothstep(lScr.z - 1.85, lScr.z - 0.65, maxOpenZ);
            float edgeMargin = min(min(lScr.x, 1.0 - lScr.x), min(lScr.y, 1.0 - lScr.y));
            centerVis = mix(rawVis, rawVis * 0.25, 1.0 - smoothstep(0.005, 0.055, edgeMargin));
        } else if (lScr.z > 0.20) {
            centerVis = 0.25;
        }
        if (centerVis <= 0.01) continue;

        vec3 lCol = uPointLightCol[i].rgb * uPointLightCol[i].w;
        float occCore = smoothstep(lightDist - 0.55, lightDist - 0.08, sceneDist) * smoothstep(-0.05, 0.35, tProj);
        float core = exp(-dPerp2 * 16.0) * 0.30 * occCore;
        float mist = 0.0;
        if (airFactor > 0.001) {
            float halfChord = sqrt(haloRad2 - dPerp2);
            float t0 = max(0.35, tProj - halfChord);
            float t1 = min(sceneDist, tProj + halfChord);
            if (t1 > t0) {
                float invH = inversesqrt(dPerp2 + 0.11);
                float volInt = (fastAtan((t1 - tProj) * invH) - fastAtan((t0 - tProj) * invH)) * invH;
                float rEnv = 1.0 - dPerp2 / haloRad2;
                rEnv *= rEnv;
                float closeDamp = smoothstep(0.65, 2.8, lightDist);
                mist = volInt * rEnv * 0.022 * airFactor * (0.42 + 0.58 * closeDamp);
            }
        }
        if (core + mist > 0.0001) {
            lanternHaze += lCol * (core + mist) * frontWallGate * centerVis * distFade * darkBoost;
        }
    }

    lanternHaze = lanternHaze / (vec3(1.0) + lanternHaze * 0.90);
    fragColor = vec4(lanternHaze, 1.0);
}