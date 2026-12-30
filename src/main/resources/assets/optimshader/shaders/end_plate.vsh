#version 330 core

layout(location = 0) in vec2 aGridUv; // 0..1 across tangent plate (u left->right, v top->bottom)

uniform mat4 uProjMat;
uniform mat4 uViewMat;
uniform mat4 uPlateBasis; // col0 = right*halfW, col1 = up*halfH, col2 = fwd

out vec2 vUv;

void main() {
    float sx = (aGridUv.x - 0.5) * 2.0;
    float sy = (0.5 - aGridUv.y) * 2.0;
    vec3 worldDir = normalize(uPlateBasis[2].xyz + uPlateBasis[0].xyz * sx + uPlateBasis[1].xyz * sy);
    vec3 vDir = mat3(uViewMat) * worldDir;
    vec4 clip = uProjMat * vec4(vDir, 0.0);

    // Hardware-clipped optical infinity strictly behind terrain & stars
    gl_Position = vec4(clip.xy, clip.w * 0.9999990, clip.w);
    vUv = aGridUv;
}