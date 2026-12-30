#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform mat4           uInvProj;
uniform mat4           uInvViewMat;
uniform float uZoomFactor;
uniform float uBeltFade;
uniform int uHasMwBelt;
uniform int            uHasMilkyWayTex;

uniform sampler2DArray uMwBelt;
uniform sampler2D      uMilkyWayTex;

#include "common/math.glsl"

vec3 hash33(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.xxy + p.yxx) * p.zyx);
}

void dirToCubeFace(vec3 rd, out float faceId, out vec2 uv) {
    vec3 a = abs(rd);
    if (a.x >= a.y && a.x >= a.z) {
        faceId = (rd.x > 0.0) ? 0.0 : 1.0;
        uv = vec2(rd.z, rd.y) / max(a.x, 1e-5);
    } else if (a.y >= a.x && a.y >= a.z) {
        faceId = (rd.y > 0.0) ? 2.0 : 3.0;
        uv = vec2(rd.x, rd.z) / max(a.y, 1e-5);
    } else {
        faceId = (rd.z > 0.0) ? 4.0 : 5.0;
        uv = vec2(rd.x, rd.y) / max(a.z, 1e-5);
    }
    uv = atan(uv) * (4.0 / PI);
}

vec3 starTint(float t) {
    vec3 blueO  = vec3(0.68, 0.85, 1.00);
    vec3 whiteA = vec3(0.96, 0.98, 1.00);
    vec3 goldG  = vec3(1.00, 0.86, 0.64);
    vec3 redM   = vec3(1.00, 0.62, 0.40);
    vec3 c = mix(blueO, whiteA, smoothstep(0.0, 0.50, t));
    c = mix(c, goldG, smoothstep(0.50, 0.85, t));
    return mix(c, redM, smoothstep(0.85, 1.0, t));
}

vec3 evalFovInvariantStars(float faceId, vec2 faceUv, float gridN, float densityCut, float radPerPx, float inten) {
    float pxInCells = radPerPx * (gridN / (0.5 * PI));
    float vis = 1.0 - smoothstep(0.055, 0.090, pxInCells);
    if (vis <= 0.001) return vec3(0.0);

    vec2 p  = (faceUv * 0.5 + 0.5) * gridN;
    vec2 id = floor(p);
    vec2 f  = fract(p) - 0.5;
    vec3 h  = hash33(vec3(id, faceId * 41.0 + gridN));
    if (h.z < densityCut) return vec3(0.0);

    vec2 off = (h.xy - 0.5) * 0.60;
    float r  = length(f - off);
    if (r >= 0.185) return vec3(0.0);

    float mag = (h.z - densityCut) / max(1.0 - densityCut, 1e-4);
    float lum = pow(max(mag, 1e-5), 4.4);

    float sigma = clamp(pxInCells * mix(0.44, 0.62, lum), 0.0016, 0.042);
    float rMax  = min(0.185, sigma * 3.4);
    if (r >= rMax) return vec3(0.0);

    float spot = exp(-(r * r) / max(2.0 * sigma * sigma, 1e-8))
               * (1.0 - smoothstep(rMax * 0.62, rMax, r));
    return starTint(fract(h.x * 19.7 + h.y * 7.3)) * spot * lum * inten * vis;
}

vec3 sampleBeltLinear(float layer, float localDeg, float v, float mip) {
    float u = clamp((localDeg + 46.0) / 92.0, 0.001, 0.999);
    vec3 srgb = textureLod(uMwBelt, vec3(u, v, layer), mip).rgb;
    return fastToLinear(srgb);
}

void main() {
    vec2 ndc  = vUv * 2.0 - 1.0;
    vec4 vMid = uInvProj * vec4(ndc, 0.0, 1.0);
    vec4 vFar = uInvProj * vec4(ndc, 1.0, 1.0);
    vec3 vDir = normalize((vFar.xyz / vFar.w) - (vMid.xyz / vMid.w));
    vec3 rd   = normalize(mat3(uInvViewMat) * vDir);

    float radPerPx = max(length(dFdx(rd)), length(dFdy(rd)));
    float zoom     = clamp(uZoomFactor, 0.0, 1.5);

    float ct = cos(radians(34.0));
    float st = sin(radians(34.0));
    vec3 rdGal = vec3(rd.x * ct - rd.y * st, rd.x * st + rd.y * ct, rd.z);

    float lon    = atan(rdGal.x, -rdGal.z);
    float lat    = asin(clamp(rdGal.y, -1.0, 1.0));
    float lonDeg = degrees(lon);
    float latDeg = degrees(lat);

    vec3 mwColor = vec3(0.0);
    float mwDustT = 1.0;

    if (uHasMwBelt != 0) {
        if (abs(latDeg) < 48.0) {
            float s        = mod(lonDeg + 180.0, 360.0);
            float layer    = clamp(floor(s / 90.0), 0.0, 3.0);
            float localDeg = mod(s, 90.0) - 45.0;
            float v        = clamp((48.0 - latDeg) / 96.0, 0.001, 0.999);
            float mip      = clamp(log2(max(radPerPx * (4096.0 / radians(92.0)), 1e-4)), 0.0, 6.0);

            vec3 mwLin = sampleBeltLinear(layer, localDeg, v, mip);

            // C1-continuous cross-fade across the 2-deg overlap (eliminates vertical strip seams!)
            if (localDeg > 44.0) {
                float nextLayer = mod(layer + 1.0, 4.0);
                float wNext     = smoothstep(44.0, 46.0, localDeg);
                mwLin = mix(mwLin, sampleBeltLinear(nextLayer, localDeg - 90.0, v, mip), wNext);
            } else if (localDeg < -44.0) {
                float prevLayer = mod(layer + 3.0, 4.0);
                float wPrev     = smoothstep(-44.0, -46.0, localDeg);
                mwLin = mix(mwLin, sampleBeltLinear(prevLayer, localDeg + 90.0, v, mip), wPrev);
            }

            float latFade = smoothstep(48.0, 44.5, abs(latDeg));
            mwLin *= latFade;
            mwLin = max(mwLin - vec3(0.0022, 0.0030, 0.0056), vec3(0.0));
            mwLin = pow(max(mwLin, vec3(1e-6)), vec3(1.12)) * step(vec3(1e-5), mwLin) * 0.88;

            float mwLum = dot(mwLin, vec3(0.2126, 0.7152, 0.0722));
            mwColor = mwLin;
            float inBand = exp(-(rdGal.y * rdGal.y) * 18.0);
            mwDustT = mix(1.0, smoothstep(0.003, 0.045, mwLum), inBand * 0.72);
        }
    } else if (uHasMilkyWayTex != 0) {
        vec2 mwUv = vec2(fract(lon / (2.0 * PI) + 0.5), clamp(0.5 - lat / PI, 0.001, 0.999));
        float mip = clamp(log2(max(radPerPx * 4096.0 / (2.0 * PI), 1e-4)), 0.0, 6.0);
        vec3 mwSrgb = textureLod(uMilkyWayTex, mwUv, mip).rgb;
        mwColor = fastToLinear(mwSrgb) * 0.78;
    }

    vec3 deepSpace = vec3(0.0011, 0.0018, 0.0038);
    vec3 bgStars   = vec3(0.0);
    if (zoom > 0.35) {
        float mwBand = exp(-(rdGal.y * rdGal.y) * 14.0);
        float faceId;
        vec2 faceUv;
        dirToCubeFace(rdGal, faceId, faceUv);
        bgStars += evalFovInvariantStars(faceId, faceUv, 360.0, 0.93 - 0.14 * mwBand, radPerPx, 0.22 * smoothstep(0.35, 1.05, zoom));
        bgStars += evalFovInvariantStars(faceId, faceUv, 720.0, 0.95 - 0.16 * mwBand, radPerPx, 0.24 * smoothstep(0.65, 1.35, zoom));
    }

    vec3 colLin = deepSpace + mwColor * uBeltFade + bgStars * mix(1.0, mwDustT, uBeltFade);
    vec3 disp   = colLin / (1.0 + max(colLin - 0.96, vec3(0.0)) * 0.36);
    fragColor = vec4(fastToSrgb(disp), 1.0);
}