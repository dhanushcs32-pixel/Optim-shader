#version 330 core

uniform mat4 uInvViewProj;
out vec3 vRayDir;

void main() {
    // Fullscreen triangle via gl_VertexID (0, 1, 2)
    vec2 uv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    vec2 ndc = uv * 2.0 - 1.0;
    gl_Position = vec4(ndc, 1.0, 1.0);

    // Unproject at mid-depth (ndc.z = 0.0) instead of far plane for stable float precision
    vec4 worldMid = uInvViewProj * vec4(ndc, 0.0, 1.0);
    vRayDir = worldMid.xyz / worldMid.w;
}
