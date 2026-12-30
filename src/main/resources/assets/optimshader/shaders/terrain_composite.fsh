#version 330 core
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uTerrainFxTex;
uniform float uAoStrength;
uniform float uAoFloor;
void main() {
    vec3 fx = texture(uTerrainFxTex, vUv).rgb;
    fx = mix(vec3(1.0), fx, uAoStrength);
    fx = max(fx, vec3(uAoFloor));
    fragColor = vec4(fx, 1.0);
}