#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSrcTex;
uniform sampler2D uSceneDepthTex;
uniform vec2  uSrcTexel;
uniform int   uIsFirstPass;
uniform float uNightFactor;
uniform float uSunsetFactor;
uniform float uTwilightDark;
uniform float uRainMorph;
uniform int   uIsNether;
uniform int   uIsEnd;

vec3 toLinear(vec3 c) {
    return c * c;
}

float karisWeight(vec3 c) {
    return 1.0 / (1.0 + dot(c, vec3(0.2126, 0.7152, 0.0722)));
}

vec3 prefilterSample(vec2 uv) {
    uv = clamp(uv, vec2(0.001), vec2(0.999));
    vec3 srgb = texture(uSrcTex, uv).rgb;
    float maxSrgb = max(srgb.r, max(srgb.g, srgb.b));
    float srgbFloor = (uIsNether != 0) ? 0.34 : ((uIsEnd != 0) ? 0.37 : 0.48);
    if (maxSrgb < srgbFloor) return vec3(0.0);

    vec3 lin = toLinear(srgb);
    float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    float d = texture(uSceneDepthTex, uv).r;

    if (uIsEnd != 0) {
        float maxC = max(lin.r, max(lin.g, lin.b));
        float minC = min(lin.r, min(lin.g, lin.b));
        float sat  = (maxC - minC) / max(maxC, 1e-4);
        bool isSky = (d >= 0.99975);
        float energy = isSky ? max(luma, maxC * 0.85) : max(luma, maxC * 0.72);
        float thresh = isSky ? 0.86 : mix(0.66, 0.34, smoothstep(0.20, 0.65, sat));
        float knee = min(0.22, thresh * 0.85);
        float soft = clamp(energy - thresh + knee, 0.0, 2.0 * knee);
        soft = (soft * soft) / max(4.0 * knee, 1e-4);
        float contrib = max(soft, energy - thresh) / max(energy, 1e-4);
        vec3 outC = lin * contrib * (isSky ? 0.34 : (0.68 + 0.45 * sat));
        return outC / (1.0 + dot(outC, vec3(0.2126, 0.7152, 0.0722)) * 0.45);
    }

    if (uIsNether != 0) {
        if (d >= 0.99975) return vec3(0.0);
        float maxC = max(lin.r, max(lin.g, lin.b));
        float minC = min(lin.r, min(lin.g, lin.b));
        float sat = (maxC - minC) / max(maxC, 1e-4);
        float orangeHot = smoothstep(0.05, 0.22, lin.g)
                        * smoothstep(0.03, 0.16, lin.g - lin.b)
                        * smoothstep(0.18, 0.50, lin.r - lin.b);
        float energy = max(luma, maxC * mix(0.72, 0.94, orangeHot));
        float baseThresh = mix(0.66, 0.42, smoothstep(0.24, 0.68, sat));
        float thresh = mix(baseThresh, 0.20, orangeHot);
        float knee = min(0.20, thresh * 0.82);
        float soft = clamp(energy - thresh + knee, 0.0, 2.0 * knee);
        soft = (soft * soft) / max(4.0 * knee, 1e-4);
        float contrib = max(soft, energy - thresh) / max(energy, 1e-4);
        float gain = mix(0.62 + 0.32 * sat, 1.38 + 0.55 * sat, orangeHot);
        vec3 tint = mix(vec3(1.0), vec3(1.16, 0.86, 0.50), orangeHot * 0.65);
        vec3 outC = lin * tint * contrib * gain;
        return outC / (1.0 + dot(outC, vec3(0.2126, 0.7152, 0.0722)) * 0.34);
    }

    bool isSky = (d >= 0.99975);
    float darkW = max(uNightFactor, uTwilightDark * 0.80);
    float maxC = max(lin.r, max(lin.g, lin.b));
    float minC = min(lin.r, min(lin.g, lin.b));
    float sat  = (maxC - minC) / max(maxC, 1e-4);
    float skyThresh = mix(mix(0.86, 0.80, uSunsetFactor), 0.96, uRainMorph);
    float geoThresh = mix(0.86, mix(0.68, 0.42, smoothstep(0.22, 0.62, sat)), darkW);
    float energy = isSky ? luma : mix(luma, max(luma, maxC * 0.82), darkW * smoothstep(0.20, 0.58, sat));
    float thresh = isSky ? skyThresh : geoThresh;
    float knee = min(0.20, thresh * 0.85);
    float soft = clamp(energy - thresh + knee, 0.0, 2.0 * knee);
    soft = (soft * soft) / max(4.0 * knee, 1e-4);
    float contrib = max(soft, energy - thresh) / max(energy, 1e-4);
    float gain = isSky ? (0.68 * (1.0 - 0.55 * uRainMorph)) : mix(0.62, 0.78 + 0.35 * sat, darkW);
    vec3 outC = lin * contrib * gain;
    return outC / (1.0 + dot(outC, vec3(0.2126, 0.7152, 0.0722)) * 0.35);
}

void main() {
    vec2 t = uSrcTexel;
    if (uIsFirstPass != 0) {
        vec2 o = t * 1.5;
        vec3 c0 = prefilterSample(vUv);
        vec3 c1 = prefilterSample(vUv + vec2(-o.x,  o.y));
        vec3 c2 = prefilterSample(vUv + vec2( o.x,  o.y));
        vec3 c3 = prefilterSample(vUv + vec2(-o.x, -o.y));
        vec3 c4 = prefilterSample(vUv + vec2( o.x, -o.y));
        float w0 = 0.28 * karisWeight(c0);
        float w1 = 0.18 * karisWeight(c1);
        float w2 = 0.18 * karisWeight(c2);
        float w3 = 0.18 * karisWeight(c3);
        float w4 = 0.18 * karisWeight(c4);
        vec3 res = (c0 * w0 + c1 * w1 + c2 * w2 + c3 * w3 + c4 * w4) / max(w0 + w1 + w2 + w3 + w4, 1e-5);
        fragColor = vec4(max(res, vec3(0.0)), 1.0);
        return;
    }

    vec3 a = texture(uSrcTex, clamp(vUv + vec2(-2.0 * t.x,  2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 b = texture(uSrcTex, clamp(vUv + vec2( 0.0,        2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 c = texture(uSrcTex, clamp(vUv + vec2( 2.0 * t.x,  2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 d = texture(uSrcTex, clamp(vUv + vec2(-2.0 * t.x,  0.0),       vec2(0.001), vec2(0.999))).rgb;
    vec3 e = texture(uSrcTex, clamp(vUv,                                vec2(0.001), vec2(0.999))).rgb;
    vec3 f = texture(uSrcTex, clamp(vUv + vec2( 2.0 * t.x,  0.0),       vec2(0.001), vec2(0.999))).rgb;
    vec3 g = texture(uSrcTex, clamp(vUv + vec2(-2.0 * t.x, -2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 h = texture(uSrcTex, clamp(vUv + vec2( 0.0,       -2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 i = texture(uSrcTex, clamp(vUv + vec2( 2.0 * t.x, -2.0 * t.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 j = texture(uSrcTex, clamp(vUv + vec2(-t.x,  t.y),             vec2(0.001), vec2(0.999))).rgb;
    vec3 k = texture(uSrcTex, clamp(vUv + vec2( t.x,  t.y),             vec2(0.001), vec2(0.999))).rgb;
    vec3 l = texture(uSrcTex, clamp(vUv + vec2(-t.x, -t.y),             vec2(0.001), vec2(0.999))).rgb;
    vec3 m = texture(uSrcTex, clamp(vUv + vec2( t.x, -t.y),             vec2(0.001), vec2(0.999))).rgb;

    vec3 res = e * 0.125
             + (a + c + g + i) * 0.03125
             + (b + d + f + h) * 0.0625
             + (j + k + l + m) * 0.125;
    fragColor = vec4(max(res, vec3(0.0)), 1.0);
}