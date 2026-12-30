#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSceneColorTex;
uniform sampler2D uSceneDepthTex;
uniform sampler2D uPrevGodrayTex;
uniform float uTemporalBlend;
uniform vec3 uSunScreenUV;
uniform vec3 uSunLin;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uStormDarken;
uniform float uRainMorph;
uniform float uNightFactor;
uniform float uAspect;
uniform int   uFrameIndex;

#include "common/math.glsl"

void main() {
    if (uSunScreenUV.z <= 0.005) {
        fragColor = vec4(0.0);
        return;
    }

    vec2 delta = uSunScreenUV.xy - vUv;
    float aspectDist = length(delta * vec2(uAspect, 1.0));
    float radialCone = exp(-aspectDist * mix(2.45, 1.60, uSunsetFactor));
    if (radialCone <= 0.008) {
        vec3 prevR = (uTemporalBlend < 0.99) ? (textureLod(uPrevGodrayTex, vUv, 0.0).rgb * (1.3889 * (1.0 - uTemporalBlend))) : vec3(0.0);
        fragColor = vec4(clamp(prevR, vec3(0.0), vec3(2.2)), 1.0);
        return;
    }

    float rawLen = length(delta);
    float clampScale = (rawLen > 0.68) ? (0.68 / rawLen) : 1.0;
    vec2 marchVec = delta * clampScale;

    float jitter = fract(ignHash(gl_FragCoord.xy) + float(uFrameIndex & 15) * 0.61803398875);
    const int STEPS = 20;
    const float INV_STEPS = 1.0 / float(STEPS);
    float t0 = (0.30 + 0.55 * jitter) * INV_STEPS;
    vec2 uvStep = marchVec * (0.88 * INV_STEPS);
    vec2 suv = vUv + marchVec * (0.88 * t0);

    float kProx = 3.8 * aspectDist * clampScale * 0.88;
    float curProx = exp(-3.8 * aspectDist + kProx * t0);
    float proxStepMul = exp(kProx * INV_STEPS);

    float decay = 1.0;
    float acc = 0.0;
    float weightSum = 0.0;

    for (int i = 0; i < STEPS; ++i) {
        if (any(lessThan(suv, vec2(0.002))) || any(greaterThan(suv, vec2(0.998)))) break;

        float d = textureLod(uSceneDepthTex, suv, 0.0).r;
        if (d >= 0.99975) {
            vec3 skyCol = textureLod(uSceneColorTex, suv, 0.0).rgb;
            float luma = dot(skyCol, vec3(0.299, 0.587, 0.114));
            float maxSky = max(skyCol.r, max(skyCol.g, skyCol.b));
            float warmW = clamp(uSunsetFactor * 0.65 + uDuskFactor * 0.45, 0.0, 0.85);
            float skyEnergy = mix(luma, maxSky, warmW);
            float skyGap = smoothstep(mix(0.40, 0.26, uSunsetFactor), mix(0.92, 0.76, uSunsetFactor), skyEnergy);
            acc += skyGap * (0.52 + 1.02 * curProx) * decay;
        }
        weightSum += decay;
        decay *= 0.935;
        curProx *= proxStepMul;
        suv += uvStep;
    }

    float shaft = (acc / max(weightSum, 1e-4)) * radialCone * uSunScreenUV.z;
    float curDepth = textureLod(uSceneDepthTex, vUv, 0.0).r;
    float fgBoost = (curDepth < 0.99975) ? 0.80 : 0.88;
    float stormAtten = 1.0 - smoothstep(0.08, 0.85, max(uStormDarken, uRainMorph));
    vec3 rayTint = mix(uSunLin, vec3(1.16, 0.68, 0.34), uSunsetFactor * 0.74);
    rayTint = mix(rayTint, vec3(1.05, 0.48, 0.72), uDuskFactor * 0.55);
    vec3 outRay = clamp(rayTint * shaft * fgBoost * stormAtten * (1.0 - uNightFactor * 0.96), vec3(0.0), vec3(2.2));
    if (uTemporalBlend < 0.99) {
        vec3 prevRay = min(textureLod(uPrevGodrayTex, vUv, 0.0).rgb * 1.3889, vec3(2.2));
        outRay = mix(prevRay, outRay, uTemporalBlend);
    }
    fragColor = vec4(outRay, 1.0);
}