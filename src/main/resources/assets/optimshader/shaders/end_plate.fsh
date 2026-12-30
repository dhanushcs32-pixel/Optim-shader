#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uPlateTex;
uniform float     uGain;
uniform float     uOcclude;
uniform float     uZoomFactor;

#include "common/math.glsl"
#include "common/end_common.glsl"

void main() {
    float zoom = clamp(uZoomFactor, 0.0, 1.5);
    vec4 tex = sampleSharpened2D(uPlateTex, vUv, zoom, 0.55);
    float rDist = length(vUv - 0.5);
    float radFade = smoothstep(0.495, 0.30, rDist);
    float softA   = tex.a * radFade;
    if (softA <= 0.002 || uGain <= 0.001) discard;
    vec3 lin = fastToLinear(tex.rgb);
    float blackFloor = mix(0.0055, 0.010, smoothstep(0.28, 0.48, rDist));
    lin = max(lin - vec3(blackFloor), vec3(0.0));
    float zLift = mix(1.08, 1.28, smoothstep(0.20, 1.15, zoom));
    lin = pow(max(lin, vec3(1e-6)), vec3(1.03)) * step(vec3(1e-5), lin) * max(uGain, 0.0) * zLift;

    float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    if (luma < 1e-5) discard;

    vec3 disp = lin / (1.0 + max(lin - 0.94, vec3(0.0)) * 0.38);
    vec3 srgb = fastToSrgb(disp);
    float lumWeight = smoothstep(0.012, 0.22, luma);
    float occlAlpha = clamp(lumWeight * mix(0.32, 0.68, clamp(uOcclude, 0.0, 1.0)) * softA, 0.0, 0.72);
    fragColor = vec4(srgb * softA, occlAlpha);
}