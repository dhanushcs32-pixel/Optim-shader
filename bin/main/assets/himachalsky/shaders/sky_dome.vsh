#version 330 core

uniform mat4 uInvViewProj;
out vec3 vRayDir;

void main() {
    // Fullscreen triangle via gl_VertexID (0, 1, 2)
    vec2 uv = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
    vec2 ndc = uv * 2.0 - 1.0;
    gl_Position = vec4(ndc, 1.0, 1.0);

    // Unproject two depths and subtract so Minecraft's bobView translation cancels out cleanly
    vec4 pNear = uInvViewProj * vec4(ndc, -1.0, 1.0);
    vec4 pFar  = uInvViewProj * vec4(ndc,  0.99, 1.0);
    vRayDir = (pFar.xyz / pFar.w) - (pNear.xyz / pNear.w);
}
