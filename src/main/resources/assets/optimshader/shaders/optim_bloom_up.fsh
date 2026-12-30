#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSrcTex;
uniform vec2 uSrcTexel;
uniform float uFilterRadius;

void main() {
    // Exact separable 3x3 tent kernel via 4 hardware bilinear taps at +/-0.5 texel offsets
    vec2 h = uSrcTexel * (0.5 * uFilterRadius);
    vec3 a = texture(uSrcTex, clamp(vUv + vec2(-h.x,  h.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 b = texture(uSrcTex, clamp(vUv + vec2( h.x,  h.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 c = texture(uSrcTex, clamp(vUv + vec2(-h.x, -h.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 d = texture(uSrcTex, clamp(vUv + vec2( h.x, -h.y), vec2(0.001), vec2(0.999))).rgb;

    vec3 tent = (a + b + c + d) * 0.25;
    fragColor = vec4(tent * 0.72, 1.0);
}