float linearDist(float d) {
    return 1.0 / max(d * uDepthLin.x + uDepthLin.y, 1e-6);
}

vec3 reconstructViewPos(vec2 uv, float depth) {
    vec2 ndc = uv * 2.0 - 1.0;
    vec4 v = uInvProj[0] * ndc.x + uInvProj[1] * ndc.y + uInvProj[2] * (depth * 2.0 - 1.0) + uInvProj[3];
    return v.xyz / max(v.w, 1e-6);
}

vec3 reconstructViewNormal(sampler2D depthTex, ivec2 pix, ivec2 maxPix, vec2 exactUv, vec2 texel, vec3 vPos) {
    float dL = texelFetch(depthTex, clamp(pix + ivec2(-1,  0), ivec2(0), maxPix), 0).r;
    float dR = texelFetch(depthTex, clamp(pix + ivec2( 1,  0), ivec2(0), maxPix), 0).r;
    float dD = texelFetch(depthTex, clamp(pix + ivec2( 0, -1), ivec2(0), maxPix), 0).r;
    float dU = texelFetch(depthTex, clamp(pix + ivec2( 0,  1), ivec2(0), maxPix), 0).r;
    vec2 ndc = exactUv * 2.0 - 1.0;
    vec4 base = uInvProj[0] * ndc.x + uInvProj[1] * ndc.y + uInvProj[3];
    vec4 stepX = uInvProj[0] * (texel.x * 2.0);
    vec4 stepY = uInvProj[1] * (texel.y * 2.0);
    vec4 c2 = uInvProj[2];
    vec4 vL = (base - stepX) + c2 * (dL * 2.0 - 1.0);
    vec4 vR = (base + stepX) + c2 * (dR * 2.0 - 1.0);
    vec4 vD = (base - stepY) + c2 * (dD * 2.0 - 1.0);
    vec4 vU = (base + stepY) + c2 * (dU * 2.0 - 1.0);
    vec3 pL = vL.xyz / max(vL.w, 1e-6);
    vec3 pR = vR.xyz / max(vR.w, 1e-6);
    vec3 pD = vD.xyz / max(vD.w, 1e-6);
    vec3 pU = vU.xyz / max(vU.w, 1e-6);
    vec3 ddx = (abs(pR.z - vPos.z) < abs(vPos.z - pL.z)) ? (pR - vPos) : (vPos - pL);
    vec3 ddy = (abs(pU.z - vPos.z) < abs(vPos.z - pD.z)) ? (pU - vPos) : (vPos - pD);
    float lx2 = dot(ddx, ddx);
    float ly2 = dot(ddy, ddy);
    vec3 vNorm = vec3(0.0, 0.0, 1.0);
    if (lx2 > 1e-12 && ly2 > 1e-12) {
        vec3 crossN = cross(ddx * inversesqrt(lx2), ddy * inversesqrt(ly2));
        float n2 = dot(crossN, crossN);
        if (n2 > 1e-6) vNorm = crossN * inversesqrt(n2);
    }
    if (dot(vNorm, -vPos) < 0.0) vNorm = -vNorm;
    return vNorm;
}