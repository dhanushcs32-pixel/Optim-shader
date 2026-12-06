#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uTerrainFxTex;

void main() {
    fragColor = vec4(texture(uTerrainFxTex, vUv).rgb, 1.0);
}
