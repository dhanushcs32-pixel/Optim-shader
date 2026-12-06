#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCloudWeatherMap;
uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uTransDepthTex;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWaterHeightmap;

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
uniform vec3 uHorizonFogCol;

uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;
uniform float uRainMorph;
uniform float uFogStart;
uniform float uFogEnd;
uniform int uWaterMode;        // 0 = Beas + SSR, 1 = Fast (No SSR)
uniform int uCameraUnderwater; // 1 = Camera submerged in water

uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;
uniform vec2 uWaterMapCenterXZ;
uniform float uWaterMapSpan;
uniform float uSeaLevel;

uniform int uLiveWakeCount;
uniform vec4 uLiveWakePos[4];
uniform vec4 uLiveWakeDir[4];
uniform int uTrailWakeCount;
uniform vec4 uTrailWakes[12];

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

vec3 evalWaterWaves(vec2 xz, float dist, float rainAmt, out float wakeFoam) {
    wakeFoam = 0.0;
    float distAtten = exp(-dist * 0.0085);
    float microAtten = exp(-dist * 0.024);

    vec2 grad = vec2(0.0);
    float t = uTime;

    const vec2 dirs[5] = vec2[5](
        vec2( 0.91,  0.41),
        vec2( 0.72, -0.69),
        vec2( 0.98, -0.18),
        vec2(-0.34,  0.94),
        vec2( 0.56,  0.83)
    );
    const float freqs[5]  = float[5](0.52, 0.86, 1.48, 2.35, 3.85);
    const float speeds[5] = float[5](1.35, 1.75, 2.25, 2.80, 3.40);
    const float amps[5]   = float[5](0.040, 0.028, 0.019, 0.012, 0.007);

    float stormChop = 1.0 + uStormDarken * 0.65 + rainAmt * 0.45;
    for (int i = 0; i < 5; ++i) {
        float wFade = (i < 3) ? distAtten : microAtten;
        float phase = dot(xz, dirs[i]) * freqs[i] - t * speeds[i];
        float s = sin(phase);
        float c = cos(phase);
        float slope = c * (1.0 + 0.35 * s) * amps[i] * freqs[i] * stormChop * wFade;
        grad += dirs[i] * slope;
    }

    if (microAtten > 0.05) {
        vec2 uv1 = xz * 0.085 + vec2(t * 0.055, t * 0.028);
        vec2 uv2 = xz * 0.145 - vec2(t * 0.042, -t * 0.061);
        float n1 = texture(uCloudWeatherMap, uv1).g;
        float n2 = texture(uCloudWeatherMap, uv2).b;
        float n1x = texture(uCloudWeatherMap, uv1 + vec2(0.012, 0.0)).g;
        float n1z = texture(uCloudWeatherMap, uv1 + vec2(0.0, 0.012)).g;
        float n2x = texture(uCloudWeatherMap, uv2 + vec2(0.012, 0.0)).b;
        float n2z = texture(uCloudWeatherMap, uv2 + vec2(0.0, 0.012)).b;
        grad += (vec2(n1x - n1, n1z - n1) + vec2(n2x - n2, n2z - n2) * 0.7) * (1.75 * microAtten * stormChop);
    }

    if (rainAmt > 0.04 && dist < 34.0) {
        float rainFade = rainAmt * smoothstep(34.0, 8.0, dist);
        for (int r = 0; r < 2; ++r) {
            float scale = (r == 0) ? 2.9 : 5.0;
            vec2 gPos = xz * scale + float(r) * 19.7;
            vec2 cell = floor(gPos);
            vec2 f = fract(gPos) - 0.5;
            float rnd = hash21(cell + float(r) * 31.1);
            float cycle = t * (1.40 + 0.55 * rnd) + rnd * 17.3;
            float dropId = floor(cycle);
            if (hash21(cell + vec2(dropId * 9.3, float(r) * 37.1)) < 0.52) continue;

            float age = fract(cycle);
            vec2 center = (vec2(hash21(cell + dropId + 7.3), hash21(cell + dropId + 19.1)) - 0.5) * 0.50;
            vec2 dVec = f - center;
            float rad = length(dVec);
            float ringR = age * 0.43;
            float ring = exp(-pow((rad - ringR) * 34.0, 2.0)) * (1.0 - age) * (1.0 - age) * smoothstep(0.02, 0.09, age);
            vec2 rDir = dVec / max(rad, 1e-4);
            grad += rDir * sin((rad - ringR) * 44.0) * ring * 0.11 * rainFade;
        }
    }

    // Physical 19.47-deg Kelvin V-wakes: pure wave-slope ripples on V-arms + tight frothy stern trail (no glowing white cones)
    for (int i = 0; i < 4; ++i) {
        if (i >= uLiveWakeCount) break;
        vec4 wp = uLiveWakePos[i];
        vec4 wd = uLiveWakeDir[i];
        vec2 rel = xz - wp.xy;
        float speed = clamp(wp.z, 0.08, 1.4);
        float maxS = clamp(speed * 7.5, 3.0, 11.5);
        if (dot(rel, rel) > maxS * maxS * 1.4) continue;

        vec2 fwd = wd.xy;
        vec2 right = vec2(-fwd.y, fwd.x);
        float s = -dot(rel, fwd);
        float y = dot(rel, right);
        float halfW = max(wp.w * 0.45, 0.32);

        if (s > -halfW && s < maxS) {
            float sPos = max(s + halfW, 0.05);
            float armY = 0.35355 * sPos + halfW * 0.38;
            float distToArm = abs(abs(y) - armY);
            float armEnv = exp(-distToArm * distToArm * (4.2 / (1.0 + sPos * 0.20)))
                         * exp(-sPos * 0.24)
                         * smoothstep(-halfW, 0.30, s);
            float kWave = 5.4 / (0.65 + speed * 0.45);
            float phase = distToArm * kWave - t * 6.5 + sPos * 1.5;
            float sgnY = (y >= 0.0) ? 1.0 : -1.0;
            vec2 armNorm = normalize(right * sgnY - fwd * 0.35355);
            float amp = 0.22 * clamp(speed * 1.8, 0.20, 1.15) * armEnv;
            grad += armNorm * cos(phase) * amp;

            float insideWedge = smoothstep(armY + 0.25, armY * 0.45, abs(y)) * exp(-sPos * 0.30) * smoothstep(0.0, 0.45, s);
            grad += fwd * cos(sPos * 4.2 - t * 5.2) * (0.09 * insideWedge * clamp(speed * 1.8, 0.15, 0.9));

            // Subtle frothy stern foam strictly right behind moving hull/swimmer
            float sternFoam = exp(-y * y * 5.5) * exp(-sPos * 0.65) * smoothstep(-0.15, 0.25, s) * clamp(speed * 1.4, 0.0, 0.55);
            wakeFoam = max(wakeFoam, sternFoam);
        }
    }

    for (int i = 0; i < 12; ++i) {
        if (i >= uTrailWakeCount) break;
        vec4 tr = uTrailWakes[i];
        vec2 dVec = xz - tr.xy;
        float d2 = dot(dVec, dVec);
        float maxR = 1.6 + tr.z * 1.8;
        if (d2 > maxR * maxR) continue;
        float r = sqrt(d2);
        float age = tr.z;
        float ringR = 0.30 + age * 1.45;
        float env = exp(-pow(r - ringR, 2.0) * 4.5) * exp(-age * 1.05) * tr.w;
        vec2 rDir = dVec / max(r, 1e-4);
        grad += rDir * sin((r - ringR) * 9.0) * env * 0.14;
        wakeFoam = max(wakeFoam, exp(-d2 * 3.2) * exp(-age * 2.2) * tr.w * 0.18);
    }

    return normalize(vec3(-grad.x, 1.0, -grad.y));
}

float evalCaustics(vec2 xz, float waterDepth) {
    float t = uTime * 0.55;
    vec2 uv1 = xz * 0.13 + vec2(t * 0.07, t * 0.04);
    vec2 uv2 = xz * 0.18 - vec2(t * 0.05, -t * 0.06);
    float w1 = texture(uCloudWeatherMap, uv1).g;
    float w2 = texture(uCloudWeatherMap, uv2).b;
    float c = pow(clamp(1.0 - abs(w1 - w2) * 2.4, 0.0, 1.0), 3.6);
    float depthFocus = smoothstep(0.05, 0.45, waterDepth) * exp(-waterDepth * 0.24);
    return c * depthFocus;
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

vec3 evalSkyReflectionLinear(vec3 reflDir, vec3 worldPos) {
    vec3 rd = normalize(vec3(reflDir.x, max(reflDir.y, 0.005), reflDir.z));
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
        float solarRibbon = pow(sunHorizAlign, 2.2) * exp(-abs(rd.y - 0.02) * 8.5);
        float magentaArch = pow(sunHorizAlign, 1.1) * exp(-pow((elev - 0.22) / 0.15, 2.0));
        skyCol += vec3(0.95, 0.36, 0.08) * solarRibbon * uSunsetFactor * 0.42 * rClr;
        skyCol += vec3(0.45, 0.15, 0.32) * magentaArch * uSunsetFactor * 0.24 * rClr;
    }
    if (uDuskFactor > 0.01 && rClr > 0.02) {
        skyCol += vec3(0.68, 0.24, 0.48) * exp(-abs(rd.y - 0.10) * 5.6) * uDuskFactor * 0.34 * rClr * (1.0 - uTwilightDark * 0.45);
    }

    float twilightBand = smoothstep(-0.22, -0.02, sun.y) * smoothstep(0.10, -0.02, sun.y);
    skyCol += vec3(0.52, 0.24, 0.16) * twilightBand * exp(-abs(rd.y) * 9.0) * 0.45 * rClr * (1.0 - uDuskFactor * 0.65);

    if (uStormDarken > 0.01) {
        vec3 stormSky = vec3(0.22, 0.26, 0.33)
                      * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, max(uStormDarken, uRainMorph * 0.92) * 0.90);
    }

    // Soft Mie solar glow in reflected sky
    float sunDot = max(dot(rd, sun), 0.0);
    float sd4 = sunDot * sunDot * sunDot * sunDot;
    float sunAbove = smoothstep(-0.10, 0.03, sun.y) * (1.0 - uStormDarken * 0.85);
    skyCol += uSunColor * (sd4 * sd4 * sunDot * (0.10 + 0.24 * uSunsetFactor)) * sunAbove * (1.0 - uNightFactor * 0.94);

    float tCloud = 580.0 / max(rd.y, 0.08);
    vec2 cXZ = worldPos.xz + rd.xz * min(tCloud, 9500.0);
    float cMid = texture(uMidClouds2D, (cXZ + uCloudWind.xz * 0.8) / 2800.0).r;
    float cHigh = texture(uHighClouds2D, (cXZ + uCloudWind.xz * 1.4) / 6200.0).b;
    float cloudCov = clamp(cMid * 0.55 + cHigh * 0.38, 0.0, 0.85) * smoothstep(0.03, 0.22, rd.y);
    vec3 cloudCol = mix(vec3(0.92, 0.95, 0.99), vec3(1.0, 0.62, 0.38), uSunsetFactor);
    cloudCol = mix(cloudCol, vec3(0.22, 0.26, 0.33), uStormDarken * 0.85);
    cloudCol *= mix(1.0, 0.14, uNightFactor);
    skyCol = mix(skyCol, cloudCol, cloudCov * 0.60);

    vec3 skyLin = pow(max(skyCol, vec3(0.0)), vec3(2.2));
    return acesFilm(skyLin * mix(0.94, 1.04, uNightFactor));
}

// Foreground-leaf-safe SSR: rejects occluders standing in front of the water surface
vec4 traceSSR(vec3 vPos, vec3 vRefl, float waterWorldY, float jitter) {
    if (vRefl.z > 0.45) return vec4(0.0);

    float startDist = -vPos.z;
    float maxDist = clamp(24.0 + startDist * 0.65, 24.0, 96.0);
    vec3 prevP = vPos + vRefl * (0.18 + startDist * 0.008);

    for (int i = 1; i <= 18; ++i) {
        float f = (float(i) - 0.35 + 0.35 * jitter) / 18.0;
        float t = 0.22 + maxDist * (f * f * 0.65 + f * 0.35);
        vec3 p = vPos + vRefl * t;
        if (p.z >= -0.15) break;

        vec4 clip = uProj * vec4(p, 1.0);
        vec3 ndc = clip.xyz / clip.w;
        vec2 suv = ndc.xy * 0.5 + 0.5;
        if (any(lessThan(suv, vec2(0.002))) || any(greaterThan(suv, vec2(0.998)))) break;

        float sceneD = texture(uOpaqueDepthTex, suv).r;
        if (sceneD >= 0.9999) {
            prevP = p;
            continue;
        }

        float rayLin = -p.z;
        float sceneLin = linearDist(sceneD);
        // Reject foreground overhanging tree leaves/branches closer to the camera than the water pixel
        if (vRefl.z < 0.0 && sceneLin < startDist - 0.15) {
            prevP = p;
            continue;
        }

        float delta = rayLin - sceneLin;
        float maxThick = 0.55 + t * 0.065;

        if (delta > 0.05 && delta < maxThick) {
            vec3 lo = prevP;
            vec3 hi = p;
            vec2 hitUv = suv;
            for (int b = 0; b < 4; ++b) {
                vec3 mid = 0.5 * (lo + hi);
                vec4 mClip = uProj * vec4(mid, 1.0);
                vec2 mUv = (mClip.xy / mClip.w) * 0.5 + 0.5;
                float mD = texture(uOpaqueDepthTex, clamp(mUv, vec2(0.002), vec2(0.998))).r;
                float mLin = (mD < 0.9999) ? linearDist(mD) : 1e6;
                if (mD < 0.9999 && !(vRefl.z < 0.0 && mLin < startDist - 0.15) && (-mid.z) - mLin > 0.02) {
                    hi = mid;
                    hitUv = mUv;
                } else {
                    lo = mid;
                }
            }

            // Ensure reflected sample is genuinely above the water plane (stops underwater riverbed self-reflection)
            float finalD = texture(uOpaqueDepthTex, hitUv).r;
            if (finalD >= 0.9999) { prevP = p; continue; }
            vec3 hitV = reconstructViewPos(hitUv, finalD);
            float hitWorldY = uCamPos.y + (uInvViewMat * vec4(hitV, 1.0)).y;
            if (hitWorldY < waterWorldY - 0.25) {
                prevP = p;
                continue;
            }

            float edgeX = smoothstep(0.0, 0.12, min(hitUv.x, 1.0 - hitUv.x));
            float edgeY = smoothstep(0.0, 0.12, min(hitUv.y, 1.0 - hitUv.y));
            float distFade = smoothstep(maxDist, maxDist * 0.55, t);
            float conf = edgeX * edgeY * distFade * smoothstep(0.45, -0.05, vRefl.z);
            vec3 hitSrgb = texture(uOpaqueColorTex, hitUv).rgb;
            vec3 hitLin = pow(max(hitSrgb, vec3(0.0)), vec3(2.2));
            return vec4(hitLin, conf);
        }
        prevP = p;
    }

    return vec4(0.0);
}

bool isPixelWater(ivec2 p) {
    float dw = texelFetch(uTransDepthTex, p, 0).r;
    float db = texelFetch(uOpaqueDepthTex, p, 0).r;
    return (dw < db - 1e-7 && dw < 0.9999);
}

bool isWaterColumnNear(vec3 pos, float viewDist, out bool insideMap) {
    // Tight 2.2cm near-camera tolerance excludes hovering rain splash particle quads cleanly
    float topTol = mix(0.022, 0.24, smoothstep(12.0, 95.0, viewDist));
    vec2 rel = (pos.xz - uWaterMapCenterXZ) / uWaterMapSpan;
    if (abs(rel.x) < 0.492 && abs(rel.y) < 0.492) {
        insideMap = true;
        vec2 wr = texture(uWaterHeightmap, rel + 0.5).rg;
        return (wr.x > -500.0 && pos.y <= wr.x + topTol && pos.y >= wr.y - 1.25);
    }
    insideMap = false;
    return (pos.y >= uSeaLevel - 1.35 && pos.y <= uSeaLevel + topTol);
}

void main() {
    ivec2 texSize = textureSize(uTransDepthTex, 0);
    ivec2 maxPix  = texSize - ivec2(1);
    ivec2 pix     = clamp(ivec2(gl_FragCoord.xy), ivec2(0), maxPix);
    vec2  texel   = 1.0 / vec2(texSize);
    vec2  exactUv = (vec2(pix) + 0.5) * texel;

    float dWater = texelFetch(uTransDepthTex, pix, 0).r;
    float dBed   = texelFetch(uOpaqueDepthTex, pix, 0).r;
    bool hitTrans = (dWater < dBed - 1e-7 && dWater < 0.9999);

    vec3 sun = normalize(uSunDir);
    float sunVis = smoothstep(0.0, 0.14, sun.y) * (1.0 - uNightFactor * 0.95) * (1.0 - uStormDarken * 0.88);
    vec3 sunLin = pow(max(uSunColor, vec3(0.0)), vec3(2.2));
    float dayScale = mix(0.022, 1.0, 1.0 - max(uNightFactor * 0.96, uTwilightDark * 0.80)) * mix(1.0, 0.35, uStormDarken);
    vec3 scatterDay = mix(mix(vec3(0.014, 0.082, 0.098), vec3(0.042, 0.052, 0.068), uSunsetFactor), vec3(0.048, 0.032, 0.068), uDuskFactor);

    // ========================================================================
    // UNDERWATER MODE: Snell's Window + Total Internal Reflection + Caustics
    // ========================================================================
    if (uCameraUnderwater != 0) {
        if (!hitTrans) {
            if (dBed >= 0.9999) discard;
            vec3 vBed = reconstructViewPos(exactUv, dBed);
            float bedDist = length(vBed);
            if (bedDist > 26.0) discard;

            vec3 wBed = uCamPos + (uInvViewMat * vec4(vBed, 1.0)).xyz;
            vec2 rel = (wBed.xz - uWaterMapCenterXZ) / uWaterMapSpan;
            float surfY = uSeaLevel;
            if (abs(rel.x) < 0.492 && abs(rel.y) < 0.492) {
                float wy = texture(uWaterHeightmap, rel + 0.5).r;
                if (wy > -500.0) surfY = wy;
            }
            float subDepth = max(surfY - wBed.y, 0.1);
            float cloudVis = sampleCloudShadow(wBed, sun);
            float caust = evalCaustics(wBed.xz, subDepth) * sunVis * cloudVis * smoothstep(24.0, 6.0, bedDist);
            if (caust <= 0.004) discard;

            vec3 bedLin = pow(max(texelFetch(uOpaqueColorTex, pix, 0).rgb, vec3(0.0)), vec3(2.2));
            bedLin += bedLin * sunLin * caust * 1.35;
            vec3 outLin = bedLin / (1.0 + max(bedLin - 0.85, vec3(0.0)) * 0.45);
            fragColor = vec4(pow(clamp(outLin, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
            return;
        }

        vec3 vWater = reconstructViewPos(exactUv, dWater);
        vec3 wWaterRel = (uInvViewMat * vec4(vWater, 1.0)).xyz;
        vec3 worldPos = uCamPos + wWaterRel;
        vec3 viewWorldDir = normalize(wWaterRel);

        bool inM1, inM2;
        float uViewDist = length(vWater); if (!isWaterColumnNear(worldPos + vec3(viewWorldDir.x, 0.0, viewWorldDir.z) * 0.06, uViewDist, inM1) && !isWaterColumnNear(worldPos, uViewDist, inM2)) {
            discard;
        }

        float viewDist = length(vWater);
        float wakeFoam = 0.0;
        vec3 wNormUp = evalWaterWaves(worldPos.xz, viewDist, uRainMorph, wakeFoam);
        float cloudVis = sampleCloudShadow(worldPos, sun);
        vec3 scatterCol = scatterDay * dayScale * mix(0.45, 1.0, cloudVis);

        float cosInc = clamp(dot(viewWorldDir, wNormUp), 0.0, 1.0);
        float snellWin = smoothstep(0.60, 0.72, cosInc);

        vec2 snellOff = wNormUp.xz * clamp(0.055 * exp(-viewDist * 0.025), 0.012, 0.055);
        ivec2 snellPix = clamp(ivec2((exactUv + snellOff) * vec2(texSize)), ivec2(0), maxPix);
        if (texelFetch(uOpaqueDepthTex, snellPix, 0).r <= dWater + 1e-5) {
            snellPix = pix;
        }
        vec3 airLin = pow(max(texelFetch(uOpaqueColorTex, snellPix, 0).rgb, vec3(0.0)), vec3(2.2));
        float ringShimmer = exp(-pow((cosInc - 0.66) * 14.0, 2.0)) * (0.20 + 0.55 * sunVis * cloudVis);
        airLin += mix(vec3(0.06, 0.24, 0.28), sunLin * 0.35, 0.35) * ringShimmer;

        vec3 tirRefl = scatterCol * 1.25;
        if (uWaterMode == 0 && snellWin < 0.98) {
            vec3 vNormDown = normalize((uViewMat * vec4(-wNormUp, 0.0)).xyz);
            vec3 vReflDown = reflect(normalize(vWater), vNormDown);
            vec4 ssrDown = traceSSR(vWater, vReflDown, worldPos.y - 40.0, bayer4(gl_FragCoord.xy));
            tirRefl = mix(tirRefl, ssrDown.rgb * 0.85 + scatterCol * 0.20, ssrDown.a);
        }

        vec3 surfLin = mix(tirRefl, airLin, snellWin);
        vec3 eyeTrans = exp(-SIGMA_ABS * min(viewDist, 22.0) * 0.55);
        vec3 finalLin = surfLin * eyeTrans + scatterCol * (1.0 - eyeTrans);
        vec3 dispLin = finalLin / (1.0 + max(finalLin - 0.85, vec3(0.0)) * 0.45);
        fragColor = vec4(pow(clamp(dispLin, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
        return;
    }

    // ========================================================================
    // ABOVE-WATER MODE: Horizon-Range Beas River Optics + Leaf-Safe SSR/Refraction
    // ========================================================================
    if (!hitTrans) {
        discard;
    }

    vec3 vWater = reconstructViewPos(exactUv, dWater);
    vec3 wWaterRel = (uInvViewMat * vec4(vWater, 1.0)).xyz;
    vec3 worldPos = uCamPos + wWaterRel;
    vec3 viewWorldDir = normalize(wWaterRel);

        float viewDist = length(vWater);
    vec3 horizNudge = vec3(viewWorldDir.x, 0.0, viewWorldDir.z);
    bool inMap1 = false;
    bool inMap2 = false;
    bool ok1 = isWaterColumnNear(worldPos + horizNudge * 0.05, viewDist, inMap1);
    bool ok2 = ok1 || isWaterColumnNear(worldPos + horizNudge * 0.14, viewDist, inMap2);
    if (!ok2) {
        discard;
    }
    bool insideMap = ok1 ? inMap1 : inMap2;

    // Contiguous-water-neighbor geometric normal (100% eliminates false waterfalls on leaf holes & shorelines!)
    vec3 wGeoNorm = vec3(0.0, 1.0, 0.0);
    bool isWaterfall = false;
    if (insideMap && viewDist < 96.0) {
        ivec2 pixR = clamp(pix + ivec2( 1,  0), ivec2(0), maxPix);
        ivec2 pixL = clamp(pix + ivec2(-1,  0), ivec2(0), maxPix);
        ivec2 pixU = clamp(pix + ivec2( 0,  1), ivec2(0), maxPix);
        ivec2 pixD = clamp(pix + ivec2( 0, -1), ivec2(0), maxPix);

        float zTol = max(0.32, viewDist * 0.025);
        bool hasX = false;
        vec3 ddx = vec3(0.0);
        if (isPixelWater(pixR)) {
            vec3 pR = reconstructViewPos(exactUv + vec2(texel.x, 0.0), texelFetch(uTransDepthTex, pixR, 0).r);
            if (abs(pR.z - vWater.z) < zTol) { ddx = pR - vWater; hasX = true; }
        }
        if (!hasX && isPixelWater(pixL)) {
            vec3 pL = reconstructViewPos(exactUv - vec2(texel.x, 0.0), texelFetch(uTransDepthTex, pixL, 0).r);
            if (abs(vWater.z - pL.z) < zTol) { ddx = vWater - pL; hasX = true; }
        }

        bool hasY = false;
        vec3 ddy = vec3(0.0);
        if (isPixelWater(pixU)) {
            vec3 pU = reconstructViewPos(exactUv + vec2(0.0, texel.y), texelFetch(uTransDepthTex, pixU, 0).r);
            if (abs(pU.z - vWater.z) < zTol) { ddy = pU - vWater; hasY = true; }
        }
        if (!hasY && isPixelWater(pixD)) {
            vec3 pD = reconstructViewPos(exactUv - vec2(0.0, texel.y), texelFetch(uTransDepthTex, pixD, 0).r);
            if (abs(vWater.z - pD.z) < zTol) { ddy = vWater - pD; hasY = true; }
        }

        if (hasX && hasY) {
            vec3 vGeoNorm = normalize(cross(ddx, ddy));
            if (dot(vGeoNorm, -vWater) < 0.0) vGeoNorm = -vGeoNorm;
            wGeoNorm = normalize((uInvViewMat * vec4(vGeoNorm, 0.0)).xyz);
            if (abs(wGeoNorm.y) < 0.72) { float ax = max(abs(wGeoNorm.x), abs(wGeoNorm.z)); if (ax < 0.88) discard; isWaterfall = true; }
        }
    }

    float wakeFoam = 0.0;
    vec3 wNorm;
    if (!isWaterfall) {
        wNorm = evalWaterWaves(worldPos.xz, viewDist, uRainMorph, wakeFoam);
    } else {
        vec2 wfUv = vec2(worldPos.x + worldPos.z, worldPos.y * 0.45 + uTime * 3.8) * 0.16;
        float wfN1 = texture(uCloudWeatherMap, wfUv).g;
        float wfN2 = texture(uCloudWeatherMap, wfUv * 1.9 + vec2(0.3, uTime * 0.9)).b;
        wNorm = normalize(wGeoNorm + vec3((wfN1 - 0.5) * 0.35, (wfN2 - 0.5) * 0.35, (wfN1 - 0.5) * 0.35));
        wakeFoam = smoothstep(0.42, 0.85, wfN1 * 0.6 + wfN2 * 0.4) * 0.55;
    }

    bool hasBed = (dBed < 0.9999);
    vec3 vBed = hasBed ? reconstructViewPos(exactUv, dBed) : (vWater + normalize(vWater) * 24.0);
    vec3 wBedPos = uCamPos + (uInvViewMat * vec4(vBed, 1.0)).xyz;
    float rayWaterDist = hasBed ? max(length(vBed - vWater), 0.02) : 24.0;
    float vertDepth = hasBed ? max(worldPos.y - wBedPos.y, 0.02) : 14.0;

    // Leaf-safe & shoreline-safe refracted riverbed fetch (texelFetch + target must also be water!)
    vec2 refrOff = wNorm.xz * clamp(rayWaterDist * 0.015, 0.001, 0.028) * exp(-viewDist * 0.018) * smoothstep(0.03, 0.28, vertDepth);
    ivec2 refrPix = clamp(ivec2((exactUv + refrOff) * vec2(texSize)), ivec2(0), maxPix);
    float dBedRefr = texelFetch(uOpaqueDepthTex, refrPix, 0).r;
    float dWatRefr = texelFetch(uTransDepthTex, refrPix, 0).r;
    if (dBedRefr <= dWater + 1e-4 || dWatRefr >= dBedRefr - 1e-7) {
        refrPix = pix;
        dBedRefr = dBed;
    } else if (dBedRefr < 0.9999) {
        vec3 vBedR = reconstructViewPos((vec2(refrPix) + 0.5) * texel, dBedRefr);
        rayWaterDist = max(length(vBedR - vWater), 0.02);
        wBedPos = uCamPos + (uInvViewMat * vec4(vBedR, 1.0)).xyz;
        vertDepth = max(worldPos.y - wBedPos.y, 0.02);
    }

    vec3 bedLin = pow(max(texelFetch(uOpaqueColorTex, refrPix, 0).rgb, vec3(0.0)), vec3(2.2));
    float cloudVis = sampleCloudShadow(worldPos, sun);

    if (hasBed && !isWaterfall && sunVis > 0.02) {
        float caust = evalCaustics(wBedPos.xz, vertDepth) * sunVis * cloudVis;
        bedLin += bedLin * sunLin * caust * 1.45;
    }

    vec3 transmittance = exp(-SIGMA_ABS * min(rayWaterDist, 28.0));
    vec3 scatterCol = scatterDay * dayScale * mix(0.45, 1.0, cloudVis);
    float sss = pow(max(dot(viewWorldDir, sun), 0.0), 4.0) * clamp(1.0 - wNorm.y, 0.0, 0.35) * sunVis * cloudVis;
    scatterCol += vec3(0.03, 0.24, 0.22) * sss * 1.8;

    vec3 waterBodyLin = bedLin * transmittance + scatterCol * (1.0 - transmittance);

    vec3 Vw = -viewWorldDir;
    float NdotV = clamp(dot(wNorm, Vw), 0.001, 1.0);
    float f1 = 1.0 - NdotV; float f2 = f1 * f1; float fresnel = 0.02 + 0.98 * (f2 * f2 * f1);

    vec3 reflWorld = reflect(viewWorldDir, wNorm);
    vec3 skyReflLin = evalSkyReflectionLinear(reflWorld, worldPos);
    vec3 reflLin = skyReflLin;
    if (uWaterMode == 0 && !isWaterfall) {
        vec3 vNorm = normalize((uViewMat * vec4(wNorm, 0.0)).xyz);
        vec3 vRefl = reflect(normalize(vWater), vNorm);
        vec4 ssr = traceSSR(vWater, vRefl, worldPos.y, bayer4(gl_FragCoord.xy));
        reflLin = mix(skyReflLin, ssr.rgb, ssr.a);
    }

    vec3 Hsun = normalize(sun + Vw);
    float NdotH = max(dot(wNorm, Hsun), 0.0);
    float rough = mix(0.045, 0.14, clamp(uStormDarken * 0.6 + uRainMorph * 0.5, 0.0, 1.0));
    float a2 = rough * rough;
    float dDen = (NdotH * NdotH * (a2 - 1.0) + 1.0);
    float ggxSun = (a2 / max(PI * dDen * dDen, 1e-4)) * sunVis * cloudVis;
    vec3 sunSpec = sunLin * min(ggxSun * 0.14, 1.65);

    vec3 moonDir = -sun;
    float moonVis = smoothstep(0.02, 0.22, moonDir.y) * uNightFactor * (1.0 - uStormDarken * 0.85);
    vec3 Hmoon = normalize(moonDir + Vw);
    float mDotH = max(dot(wNorm, Hmoon), 0.0);
    float mDen = (mDotH * mDotH * (0.008 - 1.0) + 1.0);
    vec3 moonSpec = vec3(0.45, 0.62, 0.95) * min((0.008 / max(PI * mDen * mDen, 1e-4)) * moonVis * 0.05, 0.55);

    // Subtle distance-faded, noise-broken shore micro-foam (eliminates glowing 1px shoreline wireframe!)
    float foamNoise = texture(uCloudWeatherMap, worldPos.xz * 0.28 + uTime * 0.04).g;
    float shoreFade = exp(-viewDist * 0.055);
    float shoreFoam = smoothstep(0.18, 0.04, vertDepth) * smoothstep(0.015, 0.07, vertDepth)
                    * smoothstep(0.42, 0.80, foamNoise) * 0.22 * shoreFade;
    float totalFoam = clamp(shoreFoam + wakeFoam * mix(0.65, 1.15, foamNoise), 0.0, 0.72);
    vec3 foamCol = mix(vec3(0.72, 0.78, 0.84), vec3(0.48, 0.34, 0.28), uSunsetFactor)
                 * mix(0.08, 1.0, 1.0 - uNightFactor * 0.92)
                 * mix(0.45, 1.0, cloudVis)
                 * mix(1.0, 0.45, uStormDarken);

    float shoreBlend = smoothstep(0.0, 0.06, rayWaterDist);
    vec3 waterLin = mix(waterBodyLin, reflLin, fresnel * shoreBlend) + (sunSpec + moonSpec) * shoreBlend;
    waterLin = mix(waterLin, foamCol, totalFoam);

    float fogFactor = clamp((viewDist - uFogStart) / max(uFogEnd - uFogStart, 1.0), 0.0, 1.0);
    fogFactor = fogFactor * fogFactor * (3.0 - 2.0 * fogFactor);
    vec3 fogLin = pow(max(uHorizonFogCol, vec3(0.0)), vec3(2.2));
    waterLin = mix(waterLin, fogLin, fogFactor);

    vec3 displayLin = waterLin / (1.0 + max(waterLin - 0.85, vec3(0.0)) * 0.45);
    fragColor = vec4(pow(clamp(displayLin, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}
