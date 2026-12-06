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
uniform vec3 uCloudSeed;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uSkyZenith;
uniform vec3 uSkyMid;
uniform vec3 uSkyHorizon;
uniform vec3 uSkyHorizonWarm;

uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform float uManualSpectrum;
uniform float uMcVanillaNight;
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

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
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
    const float a = 2.51, b = 0.03, c = 2.43, d = 0.59, e = 0.14;
    vec3 aces = clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
    vec3 over = max(aces - vec3(0.74), vec3(0.0)) / 0.26;
    vec3 knee = vec3(0.74) + 0.215 * (over / (vec3(1.0) + 0.85 * over));
    return mix(aces, knee, step(vec3(0.74), aces));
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
        skyCol += vec3(0.68, 0.24, 0.48) * exp(-abs(rd.y - 0.10) * 5.6) * uDuskFactor * 0.34 * rClr * (1.0 - uTwilightDark * 0.45);
    }
    if (uStormDarken > 0.01) {
        vec3 stormSky = vec3(0.28, 0.33, 0.41) * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, max(uStormDarken, uRainMorph * 0.92) * 0.88);
    }

    if (uTwilightDark > 0.01) {
        float upperMask = mix(0.28, 1.0, smoothstep(0.04, 0.52, elev));
        skyCol *= mix(1.0, 0.56, uTwilightDark * (1.0 - uNightFactor * 0.85) * upperMask);
    }
    float tCloud = 580.0 / max(rd.y, 0.10);
    vec2 cXZ = worldPos.xz + uCloudSeed.xy + rd.xz * min(tCloud, 8500.0);
    float cMid = texture(uMidClouds2D, (cXZ - uCloudWind.xz * 0.8) / 3200.0).r;
    float cHigh = texture(uHighClouds2D, (cXZ - uCloudWind.xz * 1.4) / 6200.0).b;
    float cloudCov = clamp(cMid * 0.45 + cHigh * 0.32, 0.0, 0.78) * smoothstep(0.04, 0.24, rd.y);
    vec3 cloudCol = mix(vec3(0.92, 0.95, 0.99), vec3(1.0, 0.62, 0.38), uSunsetFactor);
    cloudCol = mix(cloudCol, vec3(0.26, 0.31, 0.39), uStormDarken * 0.85);
    cloudCol *= mix(1.0, 0.14, uNightFactor);
    skyCol = mix(skyCol, cloudCol, cloudCov * 0.55);

    return acesFilm(pow(max(skyCol, vec3(0.0)), vec3(2.2)) * mix(0.94, 1.04, uNightFactor));
}

// Gap-free 20-step SSR with step-scaled thickness (completely eliminates horizontal striations on trunks!)
vec4 tracePuddleSSR(vec3 vPos, vec3 vRefl, float jitter) {
    if (vRefl.z > 0.35) return vec4(0.0);
    float startDist = -vPos.z;
    float maxDist = clamp(16.0 + startDist * 0.45, 16.0, 56.0);
    float prevT = 0.08 + startDist * 0.005;
    vec3 prevP = vPos + vRefl * prevT;

    for (int i = 1; i <= 20; ++i) {
        float f = (float(i) - 0.45 + 0.45 * jitter) / 20.0;
        float t = 0.08 + maxDist * (f * f * 0.82 + f * 0.18);
        vec3 p = vPos + vRefl * t;
        if (p.z >= -0.15) break;

        vec4 clip = uProj * vec4(p, 1.0);
        vec2 suv = (clip.xy / clip.w) * 0.5 + 0.5;
        if (any(lessThan(suv, vec2(0.003))) || any(greaterThan(suv, vec2(0.997)))) break;

        float sceneD = texture(uOpaqueDepthTex, suv).r;
        if (sceneD >= 0.9999) { prevP = p; prevT = t; continue; }

        float sceneLin = linearDist(sceneD);
        if (vRefl.z < 0.0 && sceneLin < startDist - 0.15) { prevP = p; prevT = t; continue; }

        float stepSpan = max(t - prevT, 0.15);
        float maxThick = max(0.75, stepSpan * 1.55 + 0.38);
        float delta = (-p.z) - sceneLin;
        if (delta > 0.03 && delta < maxThick) {
            vec3 lo = prevP;
            vec3 hi = p;
            vec2 hitUv = suv;
            for (int b = 0; b < 4; ++b) {
                vec3 mid = 0.5 * (lo + hi);
                vec4 mc = uProj * vec4(mid, 1.0);
                vec2 mUv = (mc.xy / mc.w) * 0.5 + 0.5;
                float mD = texture(uOpaqueDepthTex, clamp(mUv, vec2(0.003), vec2(0.997))).r;
                if (mD < 0.9999 && (-mid.z) - linearDist(mD) > 0.015) {
                    hi = mid;
                    hitUv = mUv;
                } else {
                    lo = mid;
                }
            }
            float edge = smoothstep(0.0, 0.10, min(min(hitUv.x, 1.0 - hitUv.x), min(hitUv.y, 1.0 - hitUv.y)));
            float conf = edge * smoothstep(maxDist, maxDist * 0.50, t) * smoothstep(0.35, -0.05, vRefl.z);
            vec3 hitLin = pow(max(texture(uOpaqueColorTex, hitUv).rgb, vec3(0.0)), vec3(2.2));
            return vec4(hitLin, conf);
        }
        prevP = p;
        prevT = t;
    }
    return vec4(0.0);
}

// Smooth concentric rainwater splash rings (pure glassy distortion + subtle crest glint)
vec3 evalBeasPuddleGrad(vec2 xz, float dist, float rainActive) {
    if (rainActive <= 0.04 || dist > 26.0) return vec3(0.0);
    float rFade = rainActive * smoothstep(26.0, 4.0, dist);
    float t = uTime;
    vec2 grad = vec2(0.0);
    float ringFlash = 0.0;

    for (int r = 0; r < 3; ++r) {
        float scale = (r == 0) ? 2.5 : (r == 1 ? 4.0 : 6.0);
        vec2 gPos = xz * scale + float(r) * 23.17;
        vec2 cell = floor(gPos);
        vec2 f = fract(gPos) - 0.5;
        float rnd = hash21(cell + float(r) * 31.7);
        float cycle = t * (1.40 + 0.65 * rnd) + rnd * 19.3;
        float dropId = floor(cycle);
        if (hash21(cell + vec2(dropId * 7.3, float(r) * 43.1)) < 0.58) continue;

        float age = fract(cycle);
        vec2 ctr = (vec2(hash21(cell + dropId + 5.1), hash21(cell + dropId + 13.9)) - 0.5) * 0.44;
        vec2 dVec = f - ctr;
        float rad = length(dVec);
        float ringR = age * 0.43;
        float fadeOut = (1.0 - age);
        float env = exp(-pow((rad - ringR) * 20.0, 2.0)) * (fadeOut * fadeOut) * smoothstep(0.02, 0.09, age);
        grad += (dVec / max(rad, 1e-4)) * sin((rad - ringR) * 30.0) * env * 0.12 * rFade;
        ringFlash = max(ringFlash, env * rFade);
    }
    return vec3(grad, ringFlash);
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

    float dimFactor = max(uNightFactor, uTwilightDark * 0.88) * uManualSpectrum;
    float dramaticSky = max(uSunsetFactor, uDuskFactor * (1.0 - uTwilightDark * 0.45)) * (1.0 - uNightFactor * 0.90) * (1.0 - max(uStormDarken, uRainMorph) * 0.92);
    bool needNight = (dimFactor > 0.01);
    bool needSheen = (dramaticSky > 0.02 && effectFade > 0.02);
    bool needWet   = (uTerrainWetness > 0.015 && viewDist < 85.0 && effectFade > 0.02);
    bool needGi = (uGiEnabled != 0 && effectFade > 0.01);
    if (!needNight && !needSheen && !needWet && !needGi) {
        discard;
    }

    vec3 wPosRel = vec3(0.0);
    vec3 wPos = vec3(0.0);
    vec3 wNorm = vec3(0.0, 1.0, 0.0);
    vec3 viewWorldDir = vec3(0.0, 0.0, -1.0);
    vec3 Vw = vec3(0.0, 0.0, 1.0);
    float outdoorMask = 1.0;
    float blockLight = 0.0;
    vec3 nightGradeLin = vec3(1.0);

    // Compute worldPos, heightmap exposure, & surface normal ONCE (shared by Night Mob Grade, Sheen & Puddles!)
    if (needNight || needSheen || needWet) {
        wPosRel = (uInvViewMat * vec4(vPos, 1.0)).xyz;
        wPos = uCamPos + wPosRel;
        vec2 hmRel = (wPos.xz - uHeightCenterXZ) / uHeightSpan;
        if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
            vec2 hm = texture(uWorldHeightmap, hmRel + 0.5).rg;
            if (hm.r > -500.0) {
                outdoorMask = smoothstep(hm.r - 2.4, hm.r - 0.4, wPos.y);
                blockLight = hm.g;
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
            wNorm = normalize(mat3(uInvViewMat) * vNorm);
            viewWorldDir = normalize(wPosRel);
            Vw = -viewWorldDir;

            // Unified Post-Entity Manual Twilight/Night Grade (darkens terrain AND mobs/turtles/boats together!)
            if (needNight) {
                vec3 moonDir = normalize(-uSunDir);
                float moonFacing = clamp(dot(wNorm, moonDir) * 0.5 + 0.5, 0.0, 1.0);
                vec3 baseNight = mix(vec3(0.08, 0.12, 0.22), vec3(0.18, 0.24, 0.38), uMcVanillaNight);
                vec3 duskShade = mix(vec3(0.56, 0.38, 0.50), vec3(0.28, 0.22, 0.38), smoothstep(0.20, 0.72, uTwilightDark));
                vec3 gradeSrgb = mix(duskShade, baseNight, smoothstep(0.45, 0.96, dimFactor));
                gradeSrgb *= mix(0.82, 1.15, moonFacing) * mix(1.0, 0.65, uStormDarken);
                float torchProtect = smoothstep(0.08, 0.52, blockLight);
                float dimAmt = dimFactor * outdoorMask * (1.0 - torchProtect) * (1.0 - fogFactor * 0.85);
                vec3 multSrgb = mix(vec3(1.0), gradeSrgb, dimAmt);
                nightGradeLin = pow(max(multSrgb, vec3(0.0)), vec3(2.2));
                colLin *= nightGradeLin;
            }
        }
    }

    // 1. Temporal Radiance Cascades (SSGI) Ã¢â‚¬â€ attenuated cleanly during manual night override
    if (uGiEnabled != 0 && effectFade > 0.01) {
        vec3 giLin = texture(uGiTex, exactUv).rgb;
        vec3 albedoProxy = clamp(colLin * 1.15 + vec3(0.020), vec3(0.020), vec3(0.85));
        float giStrength = mix(0.45, 0.68, max(uSunsetFactor, uDuskFactor))
                         * mix(1.0, 0.28, max(uNightFactor, uTwilightDark * 0.72))
                         * mix(1.0, 0.22, dimFactor)
                         * effectFade;
        colLin += albedoProxy * giLin * giStrength;
    }

    if (outdoorMask > 0.02) {
        if (needSheen) {
            float ndv = clamp(dot(wNorm, Vw), 0.0, 1.0);
            float s1 = 1.0 - ndv;
            float s2 = s1 * s1;
            float sheen = (0.12 + 0.88 * (s2 * s2)) * smoothstep(-0.25, 0.55, wNorm.y);
            vec3 sheenCol = mix(vec3(0.42, 0.19, 0.08), vec3(0.46, 0.14, 0.38), uDuskFactor / max(uSunsetFactor + uDuskFactor, 1e-4));
            colLin += sheenCol * (0.28 + 0.72 * colLin) * sheen * dramaticSky * outdoorMask * effectFade * 0.42;
        }

        if (needWet) {
            float upFacing = smoothstep(0.68, 0.92, wNorm.y);
            float wetDistFade = smoothstep(85.0, 48.0, viewDist) * effectFade;
            float localWet = uTerrainWetness * outdoorMask * wetDistFade;

            if (localWet > 0.01 && upFacing > 0.01) {
                float macroP = texture(uCloudWeatherMap, wPos.xz * 0.075).a;
                float microP = texture(uCloudWeatherMap, wPos.xz * 0.21 + vec2(0.31, 0.17)).g;
                float puddleRaw = macroP * 0.68 + microP * 0.32;
                float puddleEdge = 0.56 - uTerrainWetness * 0.20;
                float puddleMask = smoothstep(puddleEdge, puddleEdge + 0.08, puddleRaw)
                                 * smoothstep(0.84, 0.96, wNorm.y);
                float dampRim = smoothstep(puddleEdge - 0.14, puddleEdge + 0.01, puddleRaw);

                float darken = mix(0.24, 0.48, max(puddleMask, dampRim * 0.72)) * localWet * upFacing;
                colLin *= (1.0 - darken);

                float rainDrops = max(uRainMorph, (uTerrainWetness > 0.80) ? 0.85 : 0.0);
                vec3 pRip = (puddleMask > 0.05) ? evalBeasPuddleGrad(wPos.xz, viewDist, rainDrops) : vec3(0.0);
                vec2 pGrad = pRip.xy;
                float ringFlash = pRip.z;
                vec3 wetNorm = normalize(mix(wNorm, normalize(vec3(-pGrad.x, 1.0, -pGrad.y)), puddleMask));

                // Smooth shallow puddle refraction without jagged block-edge cuts
                if (puddleMask > 0.10) {
                    ivec2 rPix = clamp(ivec2((exactUv + pGrad * 0.018) * vec2(texSize)), ivec2(0), maxPix);
                    float dDiff = abs(texelFetch(uOpaqueDepthTex, rPix, 0).r - depth);
                    float refrOk = smoothstep(0.0022, 0.0004, dDiff);
                    if (refrOk > 0.01) {
                        vec3 refrBed = pow(max(texelFetch(uOpaqueColorTex, rPix, 0).rgb, vec3(0.0)), vec3(2.2)) * nightGradeLin * (1.0 - darken);
                        colLin = mix(colLin, refrBed, puddleMask * refrOk * 0.78);
                    }
                    float puddleDepth = 0.08 + 0.30 * puddleMask;
                    vec3 puddleTrans = exp(-SIGMA_ABS * puddleDepth);
                    vec3 puddleTint = vec3(0.014, 0.042, 0.058) * mix(0.08, 1.0, 1.0 - uNightFactor * 0.92) * mix(1.0, 0.58, uStormDarken);
                    colLin = mix(colLin, colLin * puddleTrans + puddleTint * (1.0 - puddleTrans), puddleMask);
                }

                float NdotV = clamp(dot(wetNorm, Vw), 0.01, 1.0);
                float f1 = 1.0 - NdotV; float f2 = f1 * f1;
                float fresnel = 0.02 + 0.98 * (f2 * f2 * f1);

                vec4 ssr = vec4(0.0);
                if (puddleMask > 0.10) {
                    vec3 vWetNorm = normalize((uViewMat * vec4(wetNorm, 0.0)).xyz);
                    vec3 vRefl = reflect(normalize(vPos), vWetNorm);
                    ssr = tracePuddleSSR(vPos, vRefl, ignHash(gl_FragCoord.xy));
                    ssr.rgb *= nightGradeLin;
                }
                vec3 reflLin = ssr.rgb;
                if (ssr.a < 0.99) {
                    vec3 reflWorld = reflect(viewWorldDir, wetNorm);
                    vec3 skyRefl = evalWetSkyRefl(reflWorld, wPos);
                    reflLin = mix(skyRefl, ssr.rgb, ssr.a);
                }

                float puddleRefl = mix(0.16, 0.96, fresnel);
                float dampRefl   = mix(0.04, 0.34, fresnel);
                float reflAmt = localWet * upFacing * mix(dampRefl, puddleRefl, puddleMask);
                colLin = mix(colLin, reflLin, clamp(reflAmt, 0.0, 0.94));

                if (ringFlash > 0.01) {
                    float skyLuma = mix(0.065, 0.012, uNightFactor) * mix(1.0, 0.65, uStormDarken);
                    colLin += vec3(0.76, 0.85, 0.96) * skyLuma * ringFlash * puddleMask * localWet;
                }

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