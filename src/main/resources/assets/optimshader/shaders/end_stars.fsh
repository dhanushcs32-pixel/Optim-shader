#version 330 core

in vec2 vLocalPx;
in vec3 vColor;
in vec3 vPsfParams;
in float vStarGain;
in float vSpike;
in float vQuadRadPx;

out vec4 fragColor;

#include "common/math.glsl"

void main() {
    float r2 = dot(vLocalPx, vLocalPx);
    if (r2 >= vQuadRadPx * vQuadRadPx) discard;
    float r = sqrt(r2);
    float edgeFade = 1.0 - smoothstep(vQuadRadPx * 0.72, vQuadRadPx, r);

    vec3 lin;
    if (vSpike > 0.5) {
        float core = exp(-r2 * vPsfParams.x) * 1.45;
        float halo = exp(-r * vPsfParams.y) * 0.11;
        float s0 = abs(vLocalPx.y);
        float s1 = abs(0.5 * vLocalPx.y + 0.8660254 * vLocalPx.x);
        float s2 = abs(0.5 * vLocalPx.y - 0.8660254 * vLocalPx.x);
        const float INV_W = 1.0 / 0.42;
        float lenFade = exp(-r * vPsfParams.z);
        float spikes = (exp(-s0 * INV_W) + exp(-s1 * INV_W) + exp(-s2 * INV_W)) * lenFade * 0.26;
        vec3 coreCol = mix(vColor, vec3(1.0), 0.55);
        lin = (coreCol * core + vColor * (halo + spikes)) * (edgeFade * vStarGain);
    } else {
        float core = exp(-r2 * vPsfParams.x);
        lin = vColor * (core * edgeFade * vStarGain);
    }

    vec3 disp = lin / (1.0 + max(lin - 0.92, vec3(0.0)) * 0.42);
    vec3 srgb = fastToSrgb(disp);
    if (dot(srgb, srgb) < 1e-5) discard;
    fragColor = vec4(srgb, 1.0);
}