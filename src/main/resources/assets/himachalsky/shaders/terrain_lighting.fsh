#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSceneDepthTex;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWorldHeightmap;

uniform mat4 uProj;
uniform mat4 uInvProj;
uniform mat4 uInvViewMat;
uniform mat4 uFullInvViewProj;

uniform vec3 uCamPos;
uniform vec3 uSunDir;
uniform vec3 uViewSunDir;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uMcVanillaNight;
uniform float uStormDarken;

uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;
uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uFullInvRes;
uniform float uFogStart;
uniform float uFogFar;
uniform int uTerrainFxMode; // 0 = All (Cloud+GTAO+SSSS), 1 = Cloud Only

const float PI = 3.14159265;
const float HALF_PI = 1.57079632;

float bayer4(vec2 p) {
    ivec2 c = ivec2(mod(p, 4.0));
    int idx = c.x + c.y * 4;
    const float m[16] = float[16](
         0.0,  8.0,  2.0, 10.0,
        12.0,  4.0, 14.0,  6.0,
         3.0, 11.0,  1.0,  9.0,
        15.0,  7.0, 13.0,  5.0
    );
    return (m[idx] + 0.5) / 16.0;
}

float linearDist(float d) {
    return 1.0 / max(d * uDepthLin.x + uDepthLin.y, 1e-6);
}

vec3 reconstructViewPos(vec2 uv, float depth) {
    vec4 clip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 v = uInvProj * clip;
    return v.xyz / v.w;
}

vec3 reconstructWorldRel(vec2 uv, float depth) {
    vec4 clip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 w = uFullInvViewProj * clip;
    return w.xyz / w.w;
}

float fetchDepth(ivec2 pix, ivec2 maxPix) {
    return texelFetch(uSceneDepthTex, clamp(pix, ivec2(0), maxPix), 0).r;
}

float sampleCloudShadow(vec3 worldPos, vec3 sunDir) {
    if (sunDir.y <= 0.01) return 1.0;
    float aboveFade = smoothstep(uShadowRefY + 180.0, uShadowRefY + 25.0, worldPos.y);
    if (aboveFade <= 0.005) return 1.0;

    float tToRef = max(0.0, uShadowRefY - worldPos.y) / max(sunDir.y, 0.14);
    vec2 projXZ = worldPos.xz + sunDir.xz * tToRef;
    vec2 rel = (projXZ - uShadowCenterXZ) / uShadowSpan;
    vec2 uv = rel + 0.5;
    float edgeFade = smoothstep(0.49, 0.41, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;

    float r = 1.6 / 256.0;
    float s = texture(uCloudShadowMap, uv + vec2(-r, -r * 0.5)).r
            + texture(uCloudShadowMap, uv + vec2( r,  r * 0.5)).r
            + texture(uCloudShadowMap, uv + vec2(-r * 0.5,  r)).r
            + texture(uCloudShadowMap, uv + vec2( r * 0.5, -r)).r;
    return mix(1.0, s * 0.25, edgeFade * aboveFade);
}

float computeGTAO(vec2 uv, vec3 vPos, vec3 vNorm, float viewDist, float jitter, ivec2 fullSize, ivec2 maxPix) {
    if (viewDist > 92.0) return 1.0;
    vec3 viewDir = normalize(-vPos);
    float radiusWorld = clamp(0.65 + viewDist * 0.032, 0.65, 2.6);
    float screenRadius = clamp((radiusWorld * abs(uProj[1][1])) / max(viewDist, 0.25), 0.008, 0.075);
    float falloffStart2 = radiusWorld * radiusWorld * 0.22;
    float falloffEnd2   = radiusWorld * radiusWorld * 1.10;
    float invFalloff    = 1.0 / max(falloffEnd2 - falloffStart2, 1e-4);

    vec2 fullSizeF = vec2(fullSize);
    float aspect = uFullInvRes.x / max(uFullInvRes.y, 1e-6);
    float aoAcc = 0.0;

    for (int s = 0; s < 2; ++s) {
        float phi = (float(s) + jitter) * (PI * 0.5);
        vec2 dir2D = vec2(cos(phi) * aspect, sin(phi));
        vec3 sliceDir = normalize(vec3(cos(phi), sin(phi), 0.0));
        vec3 orthoDir = sliceDir - viewDir * dot(sliceDir, viewDir);
        vec3 axis = normalize(cross(orthoDir, viewDir));
        vec3 projNorm = vNorm - axis * dot(vNorm, axis);
        float projLen = length(projNorm);
        if (projLen < 1e-4) {
            aoAcc += 1.0;
            continue;
        }
        float cosN = clamp(dot(projNorm, viewDir) / projLen, -1.0, 1.0);
        float signN = (dot(projNorm, orthoDir) >= 0.0) ? 1.0 : -1.0;
        float n = signN * acos(cosN);

        float c1 = -1.0;
        float c2 = -1.0;

        for (int k = 1; k <= 3; ++k) {
            float frac = (float(k) - 0.35 + 0.35 * fract(jitter * 4.0 + float(s) * 0.5)) / 3.0;
            vec2 off = dir2D * (screenRadius * frac * frac);

            vec2 uv1 = uv + off;
            if (all(greaterThan(uv1, vec2(0.002))) && all(lessThan(uv1, vec2(0.998)))) {
                ivec2 p1 = clamp(ivec2(uv1 * fullSizeF), ivec2(0), maxPix);
                float d1 = texelFetch(uSceneDepthTex, p1, 0).r;
                if (d1 < 0.9999) {
                    vec3 diff = reconstructViewPos((vec2(p1) + 0.5) * uFullInvRes, d1) - vPos;
                    float len2 = dot(diff, diff);
                    if (len2 > 1e-4) {
                        float falloff = clamp((len2 - falloffStart2) * invFalloff, 0.0, 1.0);
                        float h = dot(diff, viewDir) * inversesqrt(len2) - 0.045;
                        c1 = max(c1, mix(h, -1.0, falloff));
                    }
                }
            }

            vec2 uv2 = uv - off;
            if (all(greaterThan(uv2, vec2(0.002))) && all(lessThan(uv2, vec2(0.998)))) {
                ivec2 p2 = clamp(ivec2(uv2 * fullSizeF), ivec2(0), maxPix);
                float d2 = texelFetch(uSceneDepthTex, p2, 0).r;
                if (d2 < 0.9999) {
                    vec3 diff = reconstructViewPos((vec2(p2) + 0.5) * uFullInvRes, d2) - vPos;
                    float len2 = dot(diff, diff);
                    if (len2 > 1e-4) {
                        float falloff = clamp((len2 - falloffStart2) * invFalloff, 0.0, 1.0);
                        float h = dot(diff, viewDir) * inversesqrt(len2) - 0.045;
                        c2 = max(c2, mix(h, -1.0, falloff));
                    }
                }
            }
        }

        float h1 = n + max(-acos(clamp(c2, -1.0, 1.0)) - n, -HALF_PI);
        float h2 = n + min( acos(clamp(c1, -1.0, 1.0)) - n,  HALF_PI);
        float sinN = sin(n);
        float vis = 0.25 * (-cos(2.0 * h1 - n) + cosN + 2.0 * h1 * sinN)
                  + 0.25 * (-cos(2.0 * h2 - n) + cosN + 2.0 * h2 * sinN);
        float visMax = max(cosN + n * sinN, 1e-4);
        aoAcc += clamp(vis / visMax, 0.0, 1.0);
    }

    float distFade = smoothstep(92.0, 46.0, viewDist);
    return mix(1.0, clamp(aoAcc * 0.5, 0.44, 1.0), distFade);
}

float computeSSSS(vec3 vPos, vec3 vNorm, float viewDist, float nDotL, float jitter, ivec2 fullSize, ivec2 maxPix) {
    if (viewDist > 78.0) return 1.0;
    float angleFade = smoothstep(0.14, 0.38, nDotL);
    if (angleFade <= 0.01) return 1.0;

    vec2 fullSizeF = vec2(fullSize);
    float maxDist = clamp(viewDist * 0.14, 1.6, 6.5);
    float slopeBias = (1.0 - clamp(nDotL, 0.0, 1.0)) * 0.09;
    float bias = 0.085 + viewDist * 0.008 + slopeBias;
    vec3 rayOrigin = vPos + vNorm * bias;
    float minDelta = 0.11 + viewDist * 0.007;
    float maxThickness = 0.32 + viewDist * 0.025;

    float occ = 0.0;
    for (int i = 0; i < 10; ++i) {
        float f = (float(i) + 0.30 + 0.70 * jitter) / 10.0;
        float dist = maxDist * (f * f * 0.72 + f * 0.28);
        vec3 p = rayOrigin + uViewSunDir * dist;
        if (p.z >= -0.05) break;

        vec4 clip = uProj * vec4(p, 1.0);
        vec3 ndc = clip.xyz / clip.w;
        vec2 suv = ndc.xy * 0.5 + 0.5;
        if (any(lessThan(suv, vec2(0.002))) || any(greaterThan(suv, vec2(0.998)))) break;

        float sceneD = texelFetch(uSceneDepthTex, clamp(ivec2(suv * fullSizeF), ivec2(0), maxPix), 0).r;
        if (sceneD >= 0.9999) continue;

        float rayLin = -p.z;
        float sceneLin = linearDist(sceneD);
        float delta = rayLin - sceneLin;
        if (delta > minDelta && delta < maxThickness) {
            float edge = smoothstep(0.0, 0.06, min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y)));
            float weight = (1.0 - f * 0.45) * edge;
            occ = max(occ, weight);
            if (occ > 0.95) break;
        }
    }

    float distFade = smoothstep(78.0, 44.0, viewDist);
    return 1.0 - occ * distFade * angleFade;
}

void main() {
    // Exact integer texelFetch + matching texel-center UV eliminates GL_NEAREST boundary Moire stripes
    ivec2 fullSize = textureSize(uSceneDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    ivec2 fullPix  = clamp(ivec2(vUv * vec2(fullSize)), ivec2(0), maxPix);
    vec2  exactUv  = (vec2(fullPix) + 0.5) * uFullInvRes;

    float depth = texelFetch(uSceneDepthTex, fullPix, 0).r;
    if (depth >= 0.9999) {
        vec3 baseNightSky = mix(vec3(0.11, 0.16, 0.28), vec3(0.24, 0.31, 0.48), uMcVanillaNight);
        float dimAmt = max(uNightFactor, uTwilightDark * 0.88);
        vec3 dimTint = mix(vec3(0.56, 0.36, 0.52), baseNightSky, smoothstep(0.25, 0.92, dimAmt));
        fragColor = vec4(mix(vec3(1.0), dimTint, dimAmt), 1.0);
        return;
    }

    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = -vPos.z;
    float depthPack = sqrt(clamp(viewDist / 256.0, 0.0, 1.0));

    float dL = fetchDepth(fullPix + ivec2(-1,  0), maxPix);
    float dR = fetchDepth(fullPix + ivec2( 1,  0), maxPix);
    float dD = fetchDepth(fullPix + ivec2( 0, -1), maxPix);
    float dU = fetchDepth(fullPix + ivec2( 0,  1), maxPix);
    vec3 pL = reconstructViewPos(exactUv - vec2(uFullInvRes.x, 0.0), dL);
    vec3 pR = reconstructViewPos(exactUv + vec2(uFullInvRes.x, 0.0), dR);
    vec3 pD = reconstructViewPos(exactUv - vec2(0.0, uFullInvRes.y), dD);
    vec3 pU = reconstructViewPos(exactUv + vec2(0.0, uFullInvRes.y), dU);

    vec3 ddx = (abs(pR.z - vPos.z) < abs(vPos.z - pL.z)) ? (pR - vPos) : (vPos - pL);
    vec3 ddy = (abs(pU.z - vPos.z) < abs(vPos.z - pD.z)) ? (pU - vPos) : (vPos - pD);
    vec3 vNorm = normalize(cross(ddx, ddy));
    vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);

    vec3 worldPos = uCamPos + reconstructWorldRel(exactUv, depth);
    vec3 sun = normalize(uSunDir);

        // Outdoor sky-exposure + torch/block-light mask (leaves & logs skipped in solidTopY!)
    vec2 hmRel = (worldPos.xz - uHeightCenterXZ) / uHeightSpan;
    float skyExposed = 1.0;
    float blockLight = 0.0;
    if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
        vec2 hm = texture(uWorldHeightmap, hmRel + 0.5).rg;
        if (hm.r > -500.0) {
            skyExposed = smoothstep(hm.r - 3.8, hm.r - 0.8, worldPos.y);
            blockLight = hm.g;
        }
    }
    float outdoorSunMask = skyExposed * smoothstep(-0.35, 0.05, wNorm.y);

    float jitter = bayer4(gl_FragCoord.xy);
    float sunVis = smoothstep(0.01, 0.14, sun.y) * (1.0 - uNightFactor * 0.96);
    float nDotL = dot(wNorm, sun);
    float sunFacing = smoothstep(-0.08, 0.28, nDotL);

    float cloudVis = sampleCloudShadow(worldPos, sun);
    float cloudShadowAmt = (1.0 - cloudVis) * sunVis * outdoorSunMask * mix(0.45, 1.0, sunFacing);

    float ao = 1.0;
    float ssssAmt = 0.0;
    if (uTerrainFxMode == 0) {
        ao = computeGTAO(exactUv, vPos, vNorm, viewDist, jitter, fullSize, maxPix);
        if (sunVis > 0.02 && outdoorSunMask > 0.05 && nDotL > 0.14) {
            float ssssVis = computeSSSS(vPos, vNorm, viewDist, nDotL, jitter, fullSize, maxPix);
            ssssAmt = (1.0 - ssssVis) * sunVis * outdoorSunMask * mix(0.35, 1.0, cloudVis);
        }
    }

    vec3 cloudShadowTint = mix(vec3(0.42, 0.48, 0.62), vec3(0.42, 0.36, 0.52), uSunsetFactor);
    vec3 contactTint     = mix(vec3(0.68, 0.73, 0.82), vec3(0.62, 0.56, 0.68), uSunsetFactor);

    // Local shadow/AO multiplier fades gently at horizon fog
    vec3 localMult = mix(vec3(1.0), cloudShadowTint, clamp(cloudShadowAmt * 0.96, 0.0, 0.96));
    localMult *= mix(vec3(1.0), contactTint, clamp(ssssAmt * 0.78, 0.0, 0.78));
    localMult *= mix(vec3(0.86, 0.90, 0.96), vec3(1.0), ao) * mix(0.70, 1.0, ao);

    // Himachal Valley IBL: Golden V-Notch sunlight & Pink/Purple Dusk sky-dome irradiance on trees, grass & cliffs
    if (uSunsetFactor > 0.01) {
        float directGold = uSunsetFactor * sunVis * outdoorSunMask * sunFacing * cloudVis * (1.0 - uStormDarken * 0.78);
        float skyGold = uSunsetFactor * skyExposed * (0.45 + 0.55 * clamp(wNorm.y, 0.0, 1.0));
        localMult *= mix(vec3(1.0), vec3(1.16, 0.84, 0.62), directGold * 0.82);
        localMult *= mix(vec3(1.0), vec3(1.04, 0.78, 0.74), skyGold * 0.42);
    }
    if (uDuskFactor > 0.01) {
        // Luminous rose-pink & violet sky-dome hemisphere tint (matches Himachal Dusk valley look!)
        float duskHemi = uDuskFactor * skyExposed * (0.55 + 0.45 * clamp(wNorm.y, 0.0, 1.0)) * (1.0 - uStormDarken * 0.55);
        vec3 duskTint = mix(vec3(0.84, 0.48, 0.76), vec3(1.06, 0.62, 0.86), clamp(dot(wNorm, sun) * 0.5 + 0.5, 0.0, 1.0));
        localMult *= mix(vec3(1.0), duskTint, duskHemi * 0.82);
    }

    float fogT = clamp((viewDist - uFogStart) / max(uFogFar - uFogStart, 1.0), 0.0, 1.0);
    fogT = fogT * fogT * (3.0 - 2.0 * fogT);
    vec3 finalMult = mix(localMult, vec3(1.0), fogT);

    float dimFactor = max(uNightFactor, uTwilightDark * 0.88);
    if (dimFactor > 0.01) {
        vec3 moonDir = normalize(-sun);
        float moonFacing = clamp(dot(wNorm, moonDir) * 0.5 + 0.5, 0.0, 1.0);
        vec3 baseNight = mix(vec3(0.11, 0.16, 0.28), vec3(0.24, 0.31, 0.48), uMcVanillaNight);
        vec3 duskShade = mix(vec3(0.56, 0.38, 0.50), vec3(0.28, 0.22, 0.38), smoothstep(0.20, 0.72, uTwilightDark));
        vec3 gradeCol  = mix(duskShade, baseNight, smoothstep(0.45, 0.96, dimFactor));
        gradeCol *= mix(0.82, 1.15, moonFacing) * mix(1.0, 0.65, uStormDarken);
        float torchProtect = smoothstep(0.08, 0.52, blockLight);
        float dimAmt = dimFactor * skyExposed * (1.0 - torchProtect) * (1.0 - fogT * 0.85);
        finalMult *= mix(vec3(1.0), gradeCol, dimAmt);
    }

    fragColor = vec4(finalMult, depthPack);
}