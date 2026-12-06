#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCloudWeatherMap;
uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
uniform sampler2D uGiTex;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWorldHeightmap;

uniform mat4 uProj;
uniform mat4 uInvProj;
uniform mat4 uViewMat;
uniform mat4 uInvViewMat;

uniform vec3 uCamPos;
uniform float uTime;
uniform vec3 uCloudWind;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uSkyZenith;
uniform vec3 uSkyMid;
uniform vec3 uSkyHorizon;
uniform vec3 uSkyHorizonWarm;

uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;
uniform float uRainMorph;
uniform float uTerrainWetness;
uniform int uGiEnabled;
uniform float uFogStart;
uniform float uFogEnd;

uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;

const float PI = 3.14159265;
const vec3 SIGMA_ABS = vec3(0.42, 0.145, 0.095);

float linearDist(float d) {
    return 1.0 / max(d * uDepthLin.x + uDepthLin.y, 1e-6);
}

vec3 reconstructViewPos(vec2 uv, float depth) {
    vec4 clip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 v = uInvProj * clip;
    return v.xyz / v.w;
}

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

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

float sampleCloudShadow(vec3 worldPos, vec3 sunDir) {
    if (sunDir.y <= 0.01) return 1.0;
    float tToRef = max(0.0, uShadowRefY - worldPos.y) / max(sunDir.y, 0.14);
    vec2 projXZ = worldPos.xz + sunDir.xz * tToRef;
    vec2 rel = (projXZ - uShadowCenterXZ) / uShadowSpan;
    float edgeFade = smoothstep(0.49, 0.41, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;
    return mix(1.0, texture(uCloudShadowMap, rel + 0.5).r, edgeFade);
}

vec3 acesFilm(vec3 x) {
    const float a = 2.51;
    const float b = 0.03;
    const float c = 2.43;
    const float d = 0.59;
    const float e = 0.14;
    return clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
}

vec3 evalWetSkyRefl(vec3 reflDir, vec3 worldPos) {
    vec3 rd = normalize(vec3(reflDir.x, max(reflDir.y, 0.01), reflDir.z));
    vec3 sun = normalize(uSunDir);
    float elev = clamp(rd.y, 0.0, 1.0);

    vec2 rdH = normalize(rd.xz + vec2(1e-5));
    vec2 sunH = normalize(sun.xz + vec2(1e-5));
    float sunHorizAlign = max(dot(rdH, sunH), 0.0);
    float warmGlow = pow(sunHorizAlign, mix(2.4, 1.25, uSunsetFactor)) * exp(-elev * mix(5.0, 2.4, uSunsetFactor));

    vec3 horizCol = mix(uSkyHorizon, uSkyHorizonWarm, clamp(warmGlow * (0.45 + 0.55 * uSunsetFactor) + uSunsetFactor * 0.24, 0.0, 1.0));
    vec3 skyCol = mix(horizCol, uSkyMid, smoothstep(0.0, 0.38, elev));
    skyCol = mix(skyCol, uSkyZenith, smoothstep(0.22, 0.86, elev));

    float rClr = 1.0 - max(uStormDarken, uRainMorph) * 0.92;
    if (uSunsetFactor > 0.01 && rClr > 0.02) {
        skyCol += vec3(0.95, 0.36, 0.08) * pow(sunHorizAlign, 2.2) * exp(-abs(rd.y - 0.02) * 8.5) * uSunsetFactor * 0.42 * rClr;
    }
    if (uDuskFactor > 0.01 && rClr > 0.02) {
        skyCol += vec3(0.85, 0.30, 0.62) * exp(-abs(rd.y - 0.14) * 5.5) * uDuskFactor * 0.38 * rClr;
    }
    if (uStormDarken > 0.01) {
        vec3 stormSky = vec3(0.22, 0.26, 0.33)
                      * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, max(uStormDarken, uRainMorph * 0.92) * 0.90);
    }

    float tCloud = 580.0 / max(rd.y, 0.10);
    vec2 cXZ = worldPos.xz + rd.xz * min(tCloud, 8500.0);
    float cMid = texture(uMidClouds2D, (cXZ + uCloudWind.xz * 0.8) / 2800.0).r;
    float cHigh = texture(uHighClouds2D, (cXZ + uCloudWind.xz * 1.4) / 6200.0).b;
    float cloudCov = clamp(cMid * 0.52 + cHigh * 0.35, 0.0, 0.80) * smoothstep(0.04, 0.24, rd.y);
    vec3 cloudCol = mix(vec3(0.92, 0.95, 0.99), vec3(1.0, 0.62, 0.38), uSunsetFactor);
    cloudCol = mix(cloudCol, vec3(0.22, 0.26, 0.33), uStormDarken * 0.85);
    cloudCol *= mix(1.0, 0.14, uNightFactor);
    skyCol = mix(skyCol, cloudCol, cloudCov * 0.58);

    return acesFilm(pow(max(skyCol, vec3(0.0)), vec3(2.2)) * mix(0.94, 1.04, uNightFactor));
}

vec4 tracePuddleSSR(vec3 vPos, vec3 vRefl, float jitter) {
    if (vRefl.z > 0.35) return vec4(0.0);
    float startDist = -vPos.z;
    float maxDist = clamp(18.0 + startDist * 0.48, 18.0, 60.0);
    vec3 prevP = vPos + vRefl * (0.14 + startDist * 0.008);

    for (int i = 1; i <= 12; ++i) {
        float f = (float(i) - 0.35 + 0.35 * jitter) / 12.0;
        float t = 0.16 + maxDist * (f * f * 0.68 + f * 0.32);
        vec3 p = vPos + vRefl * t;
        if (p.z >= -0.15) break;

        vec4 clip = uProj * vec4(p, 1.0);
        vec2 suv = (clip.xy / clip.w) * 0.5 + 0.5;
        if (any(lessThan(suv, vec2(0.003))) || any(greaterThan(suv, vec2(0.997)))) break;

        float sceneD = texture(uOpaqueDepthTex, suv).r;
        if (sceneD >= 0.9999) { prevP = p; continue; }

        float sceneLin = linearDist(sceneD);
        if (vRefl.z < 0.0 && sceneLin < startDist - 0.15) { prevP = p; continue; }

        float delta = (-p.z) - sceneLin;
        if (delta > 0.05 && delta < 0.48 + t * 0.065) {
            vec3 lo = prevP;
            vec3 hi = p;
            vec2 hitUv = suv;
            for (int b = 0; b < 3; ++b) {
                vec3 mid = 0.5 * (lo + hi);
                vec4 mc = uProj * vec4(mid, 1.0);
                vec2 mUv = (mc.xy / mc.w) * 0.5 + 0.5;
                float mD = texture(uOpaqueDepthTex, clamp(mUv, vec2(0.003), vec2(0.997))).r;
                if (mD < 0.9999 && (-mid.z) - linearDist(mD) > 0.02) {
                    hi = mid;
                    hitUv = mUv;
                } else {
                    lo = mid;
                }
            }
            float edge = smoothstep(0.0, 0.12, min(min(hitUv.x, 1.0 - hitUv.x), min(hitUv.y, 1.0 - hitUv.y)));
            float conf = edge * smoothstep(maxDist, maxDist * 0.50, t) * smoothstep(0.35, -0.05, vRefl.z);
            vec3 hitLin = pow(max(texture(uOpaqueColorTex, hitUv).rgb, vec3(0.0)), vec3(2.2));
            return vec4(hitLin, conf);
        }
        prevP = p;
    }
    return vec4(0.0);
}

// Still glassy rainwater puddle ripples: ZERO rolling river waves — only crisp fleeting raindrop impacts
vec2 evalBeasPuddleGrad(vec2 xz, float dist, float rainActive) {
    if (rainActive <= 0.04 || dist > 22.0) return vec2(0.0);
    float rFade = rainActive * smoothstep(22.0, 4.0, dist);
    float t = uTime;
    vec2 grad = vec2(0.0);

    // 3 randomized micro-splash layers (small 14-26cm concentric raindrop rings)
    for (int r = 0; r < 3; ++r) {
        float scale = (r == 0) ? 3.8 : (r == 1 ? 5.6 : 7.8);
        vec2 gPos = xz * scale + float(r) * 23.17;
        vec2 cell = floor(gPos);
        vec2 f = fract(gPos) - 0.5;
        float rnd = hash21(cell + float(r) * 31.7);
        float cycle = t * (1.65 + 0.75 * rnd) + rnd * 19.3;
        float dropId = floor(cycle);
        // Sparse organic raindrop timing (~32% of cells active at any instant)
        if (hash21(cell + vec2(dropId * 7.3, float(r) * 43.1)) < 0.66) continue;

        float age = fract(cycle);
        vec2 ctr = (vec2(hash21(cell + dropId + 5.1), hash21(cell + dropId + 13.9)) - 0.5) * 0.48;
        vec2 dVec = f - ctr;
        float rad = length(dVec);
        float ringR = age * 0.42;
        float fadeOut = (1.0 - age);
        float env = exp(-pow((rad - ringR) * 38.0, 2.0)) * (fadeOut * fadeOut) * smoothstep(0.015, 0.08, age);
        grad += (dVec / max(rad, 1e-4)) * sin((rad - ringR) * 48.0) * env * 0.055 * rFade;
    }
    return grad;
}

void main() {
    ivec2 texSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix  = texSize - ivec2(1);
    ivec2 pix     = clamp(ivec2(gl_FragCoord.xy), ivec2(0), maxPix);
    vec2  texel   = 1.0 / vec2(texSize);
    vec2  exactUv = (vec2(pix) + 0.5) * texel;

    float depth = texelFetch(uOpaqueDepthTex, pix, 0).r;
    if (depth >= 0.9999) {
        discard;
    }

    vec3 baseSrgb = texelFetch(uOpaqueColorTex, pix, 0).rgb;
    vec3 baseLin = pow(max(baseSrgb, vec3(0.0)), vec3(2.2));
    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = -vPos.z;

    float fogFactor = clamp((viewDist - uFogStart) / max(uFogEnd - uFogStart, 1.0), 0.0, 1.0);
    fogFactor = fogFactor * fogFactor * (3.0 - 2.0 * fogFactor);
    float effectFade = 1.0 - fogFactor;

    vec3 colLin = baseLin;

    // 1. Temporal Radiance Cascades (SSGI) — dialed smoothly at night so dark terrain stays grounded
    if (uGiEnabled != 0 && effectFade > 0.01) {
        vec3 giLin = texture(uGiTex, exactUv).rgb;
        vec3 albedoProxy = clamp(baseLin * 1.15 + vec3(0.025), vec3(0.025), vec3(0.85));
        float giStrength = mix(0.45, 0.68, max(uSunsetFactor, uDuskFactor)) * mix(1.0, 0.30, max(uNightFactor, uTwilightDark * 0.72)) * effectFade;
        colLin += albedoProxy * giLin * giStrength;
    }

    // Grazing Valley-IBL sky sheen on foliage, grass & cliff edges (mirrors purple/pink dusk & golden hour!)
    float dramaticSky = max(uSunsetFactor, uDuskFactor * (1.0 - uTwilightDark * 0.45)) * (1.0 - uNightFactor * 0.90) * (1.0 - max(uStormDarken, uRainMorph) * 0.92);
    if (dramaticSky > 0.02 && effectFade > 0.02) {
        vec3 wPosS = uCamPos + (uInvViewMat * vec4(vPos, 1.0)).xyz;
        vec2 hmS = (wPosS.xz - uHeightCenterXZ) / uHeightSpan;
        float outS = 1.0;
        if (abs(hmS.x) < 0.48 && abs(hmS.y) < 0.48) {
            float sy = texture(uWorldHeightmap, hmS + 0.5).r;
            if (sy > -500.0) outS = smoothstep(sy - 3.5, sy - 0.5, wPosS.y);
        }
        if (outS > 0.02) {
            float dRS = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 1,  0), ivec2(0), maxPix), 0).r;
            float dLS = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2(-1,  0), ivec2(0), maxPix), 0).r;
            float dUS = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 0,  1), ivec2(0), maxPix), 0).r;
            float dDS = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 0, -1), ivec2(0), maxPix), 0).r;
            vec3 pRS = reconstructViewPos(exactUv + vec2(texel.x, 0.0), dRS);
            vec3 pLS = reconstructViewPos(exactUv - vec2(texel.x, 0.0), dLS);
            vec3 pUS = reconstructViewPos(exactUv + vec2(0.0, texel.y), dUS);
            vec3 pDS = reconstructViewPos(exactUv - vec2(0.0, texel.y), dDS);
            vec3 dxS = (abs(pRS.z - vPos.z) < abs(vPos.z - pLS.z)) ? (pRS - vPos) : (vPos - pLS);
            vec3 dyS = (abs(pUS.z - vPos.z) < abs(vPos.z - pDS.z)) ? (pUS - vPos) : (vPos - pDS);
            vec3 vNS = normalize(cross(dxS, dyS));
            if (dot(vNS, -vPos) < 0.0) vNS = -vNS;
            vec3 wNS = normalize(mat3(uInvViewMat) * vNS);
            vec3 vDirW = normalize((uInvViewMat * vec4(vPos, 1.0)).xyz);
            float ndv = clamp(dot(wNS, -vDirW), 0.0, 1.0);
            float s1 = 1.0 - ndv;
            float s2 = s1 * s1;
            float sheen = (0.12 + 0.88 * (s2 * s2)) * smoothstep(-0.25, 0.55, wNS.y);
            vec3 sheenCol = mix(vec3(0.42, 0.19, 0.08), vec3(0.46, 0.14, 0.38), uDuskFactor / max(uSunsetFactor + uDuskFactor, 1e-4));
            colLin += sheenCol * (0.28 + 0.72 * baseLin) * sheen * dramaticSky * outS * effectFade * 0.42;
        }
    }

    // 2. Physical Beas-Style Rain-Slick Wet Ground & Puddles
    if (uTerrainWetness > 0.015 && viewDist < 85.0 && effectFade > 0.02) {
        vec3 wPos = uCamPos + (uInvViewMat * vec4(vPos, 1.0)).xyz;
        vec2 hmRel = (wPos.xz - uHeightCenterXZ) / uHeightSpan;
        float outdoorMask = 0.0;
        if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
            float surfY = texture(uWorldHeightmap, hmRel + 0.5).r;
            if (surfY > -500.0) {
                outdoorMask = smoothstep(surfY - 2.6, surfY - 0.5, wPos.y);
            }
        }

        if (outdoorMask > 0.02) {
            float dR = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 1,  0), ivec2(0), maxPix), 0).r;
            float dL = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2(-1,  0), ivec2(0), maxPix), 0).r;
            float dU = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 0,  1), ivec2(0), maxPix), 0).r;
            float dD = texelFetch(uOpaqueDepthTex, clamp(pix + ivec2( 0, -1), ivec2(0), maxPix), 0).r;
            vec3 pR = reconstructViewPos(exactUv + vec2(texel.x, 0.0), dR);
            vec3 pL = reconstructViewPos(exactUv - vec2(texel.x, 0.0), dL);
            vec3 pU = reconstructViewPos(exactUv + vec2(0.0, texel.y), dU);
            vec3 pD = reconstructViewPos(exactUv - vec2(0.0, texel.y), dD);
            vec3 ddx = (abs(pR.z - vPos.z) < abs(vPos.z - pL.z)) ? (pR - vPos) : (vPos - pL);
            vec3 ddy = (abs(pU.z - vPos.z) < abs(vPos.z - pD.z)) ? (pU - vPos) : (vPos - pD);
            vec3 vNorm = normalize(cross(ddx, ddy));
            if (dot(vNorm, -vPos) < 0.0) vNorm = -vNorm;
            vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);

            float upFacing = smoothstep(0.68, 0.94, wNorm.y);
            float wetDistFade = smoothstep(85.0, 48.0, viewDist) * effectFade;
            float localWet = uTerrainWetness * outdoorMask * wetDistFade;

            if (localWet > 0.01 && upFacing > 0.01) {
                float macroP = texture(uCloudWeatherMap, wPos.xz * 0.042).a;
                float microP = texture(uCloudWeatherMap, wPos.xz * 0.16).g;
                float puddleRaw = macroP * 0.74 + microP * 0.26;
                float puddleEdge = 0.64 - uTerrainWetness * 0.16;
                float puddleMask = smoothstep(puddleEdge, puddleEdge + 0.10, puddleRaw)
                                 * smoothstep(0.88, 0.98, wNorm.y);
                float dampRim = smoothstep(puddleEdge - 0.12, puddleEdge + 0.02, puddleRaw);

                // Porous wet darkening (wet soil/stone looks richer and deeper around & under puddles)
                float darken = mix(0.20, 0.42, max(puddleMask, dampRim * 0.65)) * localWet * upFacing;
                colLin *= (1.0 - darken);

                float rainDrops = max(uRainMorph, (uTerrainWetness > 0.88) ? 0.85 : 0.0);
                vec2 pGrad = (puddleMask > 0.05) ? evalBeasPuddleGrad(wPos.xz, viewDist, rainDrops) : vec2(0.0);
                vec3 wetNorm = normalize(mix(wNorm, normalize(vec3(-pGrad.x, 1.0, -pGrad.y)), puddleMask));

                // Shallow Beas-style refraction & Beer-Lambert tint inside real puddles
                if (puddleMask > 0.12) {
                    ivec2 rPix = clamp(ivec2((exactUv + pGrad * 0.008) * vec2(texSize)), ivec2(0), maxPix);
                    if (abs(texelFetch(uOpaqueDepthTex, rPix, 0).r - depth) < 0.0015) {
                        vec3 refrBed = pow(max(texelFetch(uOpaqueColorTex, rPix, 0).rgb, vec3(0.0)), vec3(2.2)) * (1.0 - darken);
                        colLin = mix(colLin, refrBed, puddleMask * 0.75);
                    }
                    float puddleDepth = 0.06 + 0.26 * puddleMask;
                    vec3 puddleTrans = exp(-SIGMA_ABS * puddleDepth);
                    vec3 puddleTint = vec3(0.010, 0.045, 0.055) * mix(0.06, 1.0, 1.0 - uNightFactor * 0.94) * mix(1.0, 0.42, uStormDarken);
                    colLin = mix(colLin, colLin * puddleTrans + puddleTint * (1.0 - puddleTrans), puddleMask);
                }

                vec3 viewWorldDir = normalize((uInvViewMat * vec4(vPos, 1.0)).xyz);
                vec3 Vw = -viewWorldDir;
                float NdotV = clamp(dot(wetNorm, Vw), 0.01, 1.0);
                // Physical water Fresnel (F0 = 0.02): transparent looking straight down, mirror-like at grazing angles!
                float f1 = 1.0 - NdotV; float f2 = f1 * f1; float fresnel = 0.02 + 0.98 * (f2 * f2 * f1);

                vec3 reflWorld = reflect(viewWorldDir, wetNorm);
                vec3 reflLin = evalWetSkyRefl(reflWorld, wPos);
                if (puddleMask > 0.12) {
                    vec3 vWetNorm = normalize((uViewMat * vec4(wetNorm, 0.0)).xyz);
                    vec3 vRefl = reflect(normalize(vPos), vWetNorm);
                    vec4 ssr = tracePuddleSSR(vPos, vRefl, bayer4(gl_FragCoord.xy));
                    reflLin = mix(reflLin, ssr.rgb, ssr.a);
                }

                float reflAmt = localWet * upFacing * mix(0.22, 0.96, puddleMask) * fresnel;
                colLin = mix(colLin, reflLin, clamp(reflAmt, 0.0, 0.92));

                // Crisp cloud-shadowed & storm-attenuated GGX sun/moon glints (zero milky circular spotlight!)
                vec3 sun = normalize(uSunDir);
                float cloudVis = sampleCloudShadow(wPos, sun);
                float sunVis = smoothstep(0.02, 0.16, sun.y) * (1.0 - uNightFactor * 0.96) * (1.0 - uStormDarken * 0.90) * cloudVis;
                if (sunVis > 0.01) {
                    vec3 H = normalize(sun + Vw);
                    float NdotH = max(dot(wetNorm, H), 0.0);
                    float rough = mix(0.18, 0.036, puddleMask);
                    float a2 = rough * rough;
                    float den = NdotH * NdotH * (a2 - 1.0) + 1.0;
                    float spec = min((a2 / max(PI * den * den, 1e-4)) * sunVis * 0.06, 0.85) * fresnel;
                    colLin += pow(max(uSunColor, vec3(0.0)), vec3(2.2)) * spec * localWet * upFacing;
                }
            }
        }
    }

    vec3 dispLin = colLin / (1.0 + max(colLin - 0.90, vec3(0.0)) * 0.40);
    fragColor = vec4(pow(clamp(dispLin, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}
