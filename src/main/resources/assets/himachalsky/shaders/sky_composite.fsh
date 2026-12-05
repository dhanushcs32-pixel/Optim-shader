#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSkyHalfTex;

void main() {
    fragColor = texture(uSkyHalfTex, vUv);
}
