#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTerrainFxTex;
uniform vec2 uBlurDir;

void main() {
    vec4 center = texture(uTerrainFxTex, vUv);
    float cDepth = center.a;
    if (cDepth >= 0.999) {
        fragColor = center;
        return;
    }

    const float weights[5] = float[5](0.12, 0.22, 0.32, 0.22, 0.12);
    float invSigma = 1.0 / (0.015 + cDepth * 0.028);

    vec3 sum = center.rgb * weights[2];
    float wSum = weights[2];

    for (int i = -2; i <= 2; ++i) {
        if (i == 0) continue;
        vec2 suv = clamp(vUv + uBlurDir * float(i), vec2(0.001), vec2(0.999));
        vec4 s = texture(uTerrainFxTex, suv);
        float dd = (s.a - cDepth) * invSigma;
        float w = weights[i + 2] * exp(-dd * dd * 2.5);
        sum += s.rgb * w;
        wSum += w;
    }

    fragColor = vec4(sum / max(wSum, 1e-4), cDepth);
}
