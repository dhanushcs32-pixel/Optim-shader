#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uPointLightRawTex;
uniform sampler2D uOpaqueDepthTex;
uniform vec2 uDepthLin;
uniform vec2 uHalfInvRes;
uniform vec4 uLightBounds;

float linearDist(float d) {
    return 1.0 / max(d * uDepthLin.x + uDepthLin.y, 1e-6);
}

void main() {
    vec2 pad = uHalfInvRes * 2.5;
    if (vUv.x < uLightBounds.x - pad.x || vUv.x > uLightBounds.z + pad.x
        || vUv.y < uLightBounds.y - pad.y || vUv.y > uLightBounds.w + pad.y) {
        fragColor = vec4(0.0);
        return;
    }

    ivec2 fullSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    vec2  fullSizeF = vec2(fullSize);

    float dC = texelFetch(uOpaqueDepthTex, clamp(ivec2(vUv * fullSizeF), ivec2(0), maxPix), 0).r;
    if (dC >= 0.9999) {
        fragColor = vec4(0.0);
        return;
    }

    vec4 cVal = texture(uPointLightRawTex, vUv);
    float zC = linearDist(dC);
    float invSigma = 1.0 / (0.18 + zC * 0.035);

    vec4 sum = cVal * 0.36;
    float wSum = 0.36;

    const vec2 offs[4] = vec2[4](
        vec2(-1.0,  0.0), vec2( 1.0,  0.0),
        vec2( 0.0, -1.0), vec2( 0.0,  1.0)
    );
    for (int i = 0; i < 4; ++i) {
        vec2 suv = clamp(vUv + offs[i] * uHalfInvRes, vec2(0.001), vec2(0.999));
        float dS = texelFetch(uOpaqueDepthTex, clamp(ivec2(suv * fullSizeF), ivec2(0), maxPix), 0).r;
        if (dS >= 0.9999) continue;
        float dd = (linearDist(dS) - zC) * invSigma;
        float t = max(1.0 - dd * dd * 0.55, 0.0);
        float t2 = t * t;
        float w = 0.16 * (t2 * t2);
        sum += texture(uPointLightRawTex, suv) * w;
        wSum += w;
    }

    fragColor = sum / max(wSum, 1e-4);
}