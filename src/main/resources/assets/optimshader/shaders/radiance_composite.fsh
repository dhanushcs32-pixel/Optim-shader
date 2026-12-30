#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCloudWeatherMap;
uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uTerrainFxTex;
uniform int uHasTerrainFx;
uniform float uTerrainAoStrength;
uniform float uTerrainAoFloor;
uniform sampler2D uMidClouds2D;
uniform sampler2D uHighClouds2D;
uniform sampler2D uGiTex;
uniform sampler2D uCloudBuffer2D;
uniform sampler2D uCloudShadowMap;
uniform sampler2D uWorldHeightmap;
uniform sampler2D uWaterHeightmap;
uniform sampler2D uPointLightTex;
uniform int uHasPointLightTex;

uniform mat4 uProj;
uniform mat4 uViewMat;
uniform mat4 uInvViewMat;
uniform mat4 uInvProj;

uniform vec3 uCamPos;
uniform float uCamOutdoor;
uniform float uTime;
uniform vec3 uCloudWind;
uniform vec3 uCloudSeed;
uniform vec3 uSunDir;
uniform vec3 uSunColor;
uniform vec3 uSunLin;
uniform vec3 uSkyZenith;
uniform vec3 uSkyMid;
uniform vec3 uSkyHorizon;
uniform vec3 uSkyHorizonWarm;

uniform vec3 uHazeValleyLin;
uniform vec3 uHazeMieLin;
uniform vec4 uHazeParams0; // kFall, valleyBase, valleyMax, hazeAmp
uniform vec4 uHazeParams1; // mieExp, mieSigma, sunVis, mieMax

uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform float uTwilightDark;
uniform float uManualSpectrum;
uniform float uMcVanillaNight;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;
uniform float uRainMorph;
uniform float uStratusMist;
uniform float uTerrainWetness;
uniform int uForceWet;
uniform float uLightningFlash;
uniform int uGiEnabled;
uniform int uIsNether;
uniform int uIsEnd;
uniform int uWaterPassActive;
uniform vec3 uNetherFogCol;
uniform int uHasCloudBuffer;
uniform float uMinCloudY;
uniform float uFogStart;
uniform float uFogEnd;
uniform int uPointLightCount;
uniform int uHandLightIdx;
uniform vec4 uLightBounds;
uniform vec4 uPointLightPos[24];

uniform vec4 uPointLightCol[24];

uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uHeightOriginUv;
uniform vec2 uShadowCenterXZ;
uniform float uShadowSpan;
uniform float uShadowRefY;

#include "common/math.glsl"
#include "common/depth.glsl"
#include "common/atmosphere.glsl"



float evalRainExposure(vec3 wPos) {
    vec2 rel = (wPos.xz - uHeightCenterXZ) / uHeightSpan;
    if (abs(rel.x) >= 0.475 || abs(rel.y) >= 0.475) return 1.0;
    vec2 gridP = (wPos.xz - uHeightCenterXZ) + uHeightSpan * 0.5 - 0.5;
    vec2 baseF = floor(gridP);
    vec2 f = fract(gridP);
    float invSpan = 1.0 / max(uHeightSpan, 1.0);
    float skySum = 0.0;
    float bSum = 0.0;
    float leafSum = 0.0;
    float wSum = 0.0;
    for (int oy = 0; oy <= 1; ++oy) {
        float wy = (oy == 0) ? (1.0 - f.y) : f.y;
        for (int ox = 0; ox <= 1; ++ox) {
            float wx = (ox == 0) ? (1.0 - f.x) : f.x;
            vec2 uv = (baseF + vec2(float(ox) + 0.5, float(oy) + 0.5)) * invSpan + uHeightOriginUv;
            vec4 wm = textureLod(uWaterHeightmap, uv, 0.0);
            if (wm.b <= -1500.0) continue;
            float w = wx * wy;
            skySum += smoothstep(wm.b - 0.78, wm.b - 0.52, wPos.y) * w;
            bSum += wm.a * w;
            vec4 hm = textureLod(uWorldHeightmap, uv, 0.0);
            if (hm.a > 0.5 && hm.a < 1.5 && wPos.y >= hm.r - 0.8 && wPos.y < hm.b - 0.5) {
                leafSum += w;
            }
            wSum += w;
        }
    }
    if (wSum <= 1e-4) return 1.0;
    float tightSky = skySum / wSum;
    float leafW = leafSum / wSum;
    float skyOut = tightSky;
    if (leafW > 0.01) {
        float wideSum = tightSky * 1.4;
        float wideW = 1.4;
        const vec2 rOffs[4] = vec2[4](vec2(1.45, 0.45), vec2(-1.45, -0.45), vec2(-0.45, 1.45), vec2(0.45, -1.45));
        for (int i = 0; i < 4; ++i) {
            vec2 nRel = (wPos.xz + rOffs[i] - uHeightCenterXZ) * invSpan;
            if (abs(nRel.x) >= 0.48 || abs(nRel.y) >= 0.48) continue;
            vec4 nWm = textureLod(uWaterHeightmap, (nRel + 0.5) + uHeightOriginUv, 0.0);
            if (nWm.b <= -1500.0) continue;
            wideSum += smoothstep(nWm.b - 0.78, nWm.b - 0.52, wPos.y) * 0.65;
            wideW += 0.65;
        }
        float dripNoise = (textureLod(uCloudWeatherMap, wPos.xz * 0.24, 0.0).g - 0.5) * 0.22;
        float wideSky = clamp((wideSum / wideW) + dripNoise * (1.0 - abs(tightSky * 2.0 - 1.0) * 0.35), 0.0, 1.0);
        skyOut = mix(tightSky, wideSky, leafW);
    }
    return skyOut * ((uForceWet != 0) ? 1.0 : (bSum / wSum));
}

// Projective clip-space linear 20-step Puddle SSR + scalar binary search (24 mat4 muls -> 2!)
vec4 tracePuddleSSR(vec3 vPos, vec3 vRefl, float puddleWorldY) {
    if (vRefl.z > 0.35) return vec4(0.0);
    vec4 c0 = uProj * vec4(vPos, 1.0);
    vec4 cd = uProj * vec4(vRefl, 0.0);
    vec3 q0 = vec3(c0.xy * 0.5 + c0.w * 0.5, c0.w);
    vec3 qd = vec3(cd.xy * 0.5 + cd.w * 0.5, cd.w);
    float startDist = max(q0.z, 0.05);
    float maxDist = clamp(16.0 + startDist * 0.45, 16.0, 56.0);
    float prevT = 0.08 + startDist * 0.005;
    vec4 invViewRow1 = vec4(uInvViewMat[0][1], uInvViewMat[1][1], uInvViewMat[2][1], uInvViewMat[3][1]);
    for (int i = 1; i <= 12; ++i) {
        float f = (float(i) - 0.5) * (1.0 / 12.0);
        float t = 0.08 + maxDist * (f * f * 0.68 + f * 0.32);
        vec3 q = q0 + qd * t;
        if (q.z <= 0.15) break;
        vec2 suv = q.xy / q.z;
        if (any(lessThan(suv, vec2(0.003))) || any(greaterThan(suv, vec2(0.997)))) break;
        float sceneD = textureLod(uOpaqueDepthTex, suv, 0.0).r;
        if (sceneD >= 0.9999) { prevT = t; continue; }
        float sceneLin = linearDist(sceneD);
        if (vRefl.z < 0.0 && sceneLin < startDist - 0.15) { prevT = t; continue; }
        float stepSpan = max(t - prevT, 0.15);
        float maxThick = max(0.75, stepSpan * 1.55 + 0.38);
        float delta = q.z - sceneLin;
        if (delta > 0.03 && delta < maxThick) {
            float loT = prevT;
            float hiT = t;
            vec2 hitUv = suv;
            for (int b = 0; b < 2; ++b) {
                float midT = 0.5 * (loT + hiT);
                vec3 mq = q0 + qd * midT;
                vec2 mUv = mq.xy / mq.z;
                float mD = textureLod(uOpaqueDepthTex, clamp(mUv, vec2(0.003), vec2(0.997)), 0.0).r;
                float mLin = (mD < 0.9999) ? linearDist(mD) : 1e6;
                if (mD < 0.9999 && !(vRefl.z < 0.0 && mLin < startDist - 0.15) && mq.z - mLin > 0.015) {
                    hiT = midT;
                    hitUv = mUv;
                } else {
                    loT = midT;
                }
            }
            float finalD = textureLod(uOpaqueDepthTex, hitUv, 0.0).r;
            if (finalD >= 0.9999) { prevT = t; continue; }
            vec3 hitV = reconstructViewPos(hitUv, finalD);
            float hitWorldY = uCamPos.y + dot(invViewRow1, vec4(hitV, 1.0));
            if (hitWorldY < puddleWorldY - 0.25) { prevT = t; continue; }
            float edge = smoothstep(0.0, 0.10, min(min(hitUv.x, 1.0 - hitUv.x), min(hitUv.y, 1.0 - hitUv.y)));
            float conf = edge * (1.0 - smoothstep(maxDist * 0.50, maxDist, t)) * (1.0 - smoothstep(-0.05, 0.35, vRefl.z));
            vec3 hitLin = fastToLinear(textureLod(uOpaqueColorTex, hitUv, 0.0).rgb);
            return vec4(hitLin, conf);
        }
        prevT = t;
    }
    return vec4(0.0);
}

vec3 evalOptimPuddleGrad(vec2 xz, float dist, float rainActive) {
    if (rainActive <= 0.04 || dist > 18.0) return vec3(0.0);
    float rFade = rainActive * (1.0 - smoothstep(4.0, 18.0, dist));
    float t = uTime;
    vec2 grad = vec2(0.0);
    float ringFlash = 0.0;
    for (int r = 0; r < 2; ++r) {
        float scale = (r == 0) ? 2.8 : 5.0;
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
        float envArg = (rad - ringR) * 20.0;
        float env = exp(-(envArg * envArg)) * (fadeOut * fadeOut) * smoothstep(0.02, 0.09, age);
        grad += (dVec / max(rad, 1e-4)) * sin((rad - ringR) * 30.0) * env * 0.12 * rFade;
        ringFlash = max(ringFlash, env * rFade);
    }
    return vec3(grad, ringFlash);
}

// CPU-hoisted Volumetric Valley Mist + Anisotropic Mie Haze (zero per-pixel pow(sky,2.2)!)

// 12-step clip-space linear soft-penumbra point-light shadow raymarch (zero dither dots, zero wall rings!)

// Rich Biome-Synced Nether Volumetric Cavern Fog + Drifting Smoke Wisps + Molten Lava-Sea Heat Mist
// True outer-space vacuum lighting:
//   - Deep, crisp vacuum shadow floor (no Earth-sky ambient fill)
//   - Sharp cool-white key light from HD 92206 O-star system (Az 318 NW, El +38)
//   - Subtle directional copper/rose nebular bounce only (zero atmospheric haze)
// 5-Body Astrophysical Vacuum Lighting inside NGC 3324 / Carina OB1
// Identical physical irradiance model shared by real terrain & Pass 5 distant End islands
vec3 applyEndLighting(vec3 colLin, vec3 wNorm, vec3 baseLin) {
    vec3 oStarDir  = normalize(vec3(-0.527, 0.616, -0.586)); // #1 HD 92206 O6V triple (8.5 ly NW)
    vec3 etaDir    = normalize(vec3( 0.043, 0.208,  0.977)); // #2 Trumpler 14/16 + Eta Carinae (190 ly S)
    vec3 gemDir    = normalize(vec3( 0.657, 0.407, -0.635)); // #3 Gem Cluster / NGC 3293 (92 ly NE)
    vec3 cliffDir  = normalize(vec3( 0.000, 0.156, -0.988)); // #4 Cosmic Cliffs warm softbox (-Z)
    vec3 carinaDir = normalize(vec3(-0.035, 0.140,  0.990)); // #5 Great Carina rose softbox (+Z)

    float keyN   = max(dot(wNorm, oStarDir), 0.0);
    float etaN   = max(dot(wNorm, etaDir),   0.0);
    float gemN   = max(dot(wNorm, gemDir),   0.0);
    float cliffT = clamp(dot(wNorm, cliffDir) * 0.5 + 0.5, 0.0, 1.0);
    float carT   = clamp(dot(wNorm, carinaDir) * 0.5 + 0.5, 0.0, 1.0);
    float cliffW = cliffT * cliffT;
    float carW   = carT * carT;

    // Vacuum shadow floor + crisp point-star irradiance + soft extended nebular bounce
    vec3 grade = vec3(0.145, 0.165, 0.225);
    grade += vec3(0.92, 0.96, 1.00) * (1.22 * keyN);
    grade += vec3(1.00, 0.86, 0.82) * (0.20 * etaN);
    grade += vec3(0.74, 0.88, 1.00) * (0.14 * gemN);
    grade += vec3(0.22, 0.11, 0.06) * (0.28 * cliffW);
    grade += vec3(0.16, 0.08, 0.12) * (0.22 * carW);
    float baseLum = dot(baseLin, vec3(0.2126, 0.7152, 0.0722));
    float isObsidian = (1.0 - smoothstep(0.004, 0.015, baseLum))
                     * smoothstep(0.80, 1.06, baseLin.b / max(baseLin.g, 1e-4));
    vec3 obsidianLift = mix(vec3(1.0), vec3(2.35, 2.10, 2.85), isObsidian);
    vec3 balanced = colLin * vec3(1.06, 1.04, 1.08) * obsidianLift;
    float maxC = max(baseLin.r, max(baseLin.g, baseLin.b));
    float emissiveKeep = smoothstep(0.55, 0.92, maxC);
    return mix(balanced * grade, colLin, emissiveKeep);
}


vec3 applyNetherHellLighting(vec3 colLin, vec3 wPos, vec3 wNorm, vec3 baseLin) {
    float emMax = max(baseLin.r, max(baseLin.g, baseLin.b));
    float emMin = min(baseLin.r, min(baseLin.g, baseLin.b));
    float emSat = (emMax - emMin) / max(emMax, 1e-4);
    float isEmissive = smoothstep(0.26, 0.60, emMax) * smoothstep(0.24, 0.54, emSat);
    float isMolten = smoothstep(0.26, 0.62, baseLin.r)
                   * smoothstep(0.05, 0.22, baseLin.g)
                   * smoothstep(0.03, 0.16, baseLin.g - baseLin.b)
                   * smoothstep(0.16, 0.48, baseLin.r - baseLin.b);

    float luma = dot(colLin, vec3(0.2126, 0.7152, 0.0722));
    vec3 charred = mix(vec3(luma), colLin, 0.96)
                 * mix(vec3(0.68, 0.54, 0.50), vec3(1.06, 0.92, 0.84), smoothstep(0.015, 0.22, luma));
    float dfRaw = clamp(-wNorm.y, 0.0, 1.0);
    float downFace = (dfRaw > 1e-4) ? pow(dfRaw, 1.25) : 0.0;
    float sideFace = (1.0 - abs(wNorm.y)) * 0.22;
    float heightFall = exp(-max(wPos.y - 31.0, 0.0) * 0.021) * smoothstep(27.0, 32.0, wPos.y);
    float waveN = texture(uCloudWeatherMap, wPos.xz * 0.022 + vec2(uTime * 0.016, -uTime * 0.011)).g - 0.5;
    float lavaPulse = clamp(0.84 + 0.16 * sin(uTime * 2.1 + wPos.x * 0.08 + wPos.z * 0.06) + 0.24 * waveN, 0.46, 1.24);
    vec3 underGlow = vec3(1.00, 0.26, 0.028) * (downFace + sideFace) * heightFall * lavaPulse * 0.85;
    charred += (baseLin * 1.75 + vec3(luma) * 0.22) * underGlow;

    vec3 hotEmissive = colLin * vec3(1.22, 1.08, 0.94);
    vec3 moltenBoost = colLin * vec3(1.58, 1.32, 0.86) + vec3(0.36, 0.115, 0.012) * (0.85 + 0.15 * lavaPulse);
    vec3 finalEmissive = mix(hotEmissive, moltenBoost, isMolten);
    return mix(charred, finalEmissive, max(isEmissive, isMolten));
}
vec3 evalNetherVoidFogLin(vec3 rd, vec3 biomeLin) {
    vec3 hellfireLow = mix(biomeLin * 1.45, vec3(0.30, 0.052, 0.010), 0.58);
    vec3 ashRoof     = biomeLin * 0.46 + vec3(0.024, 0.009, 0.009);
    float elevT = smoothstep(-0.26, 0.38, rd.y);
    return mix(hellfireLow, ashRoof, elevT);
}
vec3 evalNetherVoidFog(vec3 rd) {
    return evalNetherVoidFogLin(rd, fastToLinear(uNetherFogCol));
}
vec3 applyNetherAtmosphere(vec3 colLin, vec3 wPos, vec3 viewWorldDir, float viewDist, float farFog) {
    if (viewDist <= 4.0) return colLin;
    vec3 biomeLin = fastToLinear(uNetherFogCol);
    vec3 voidTarget = mix(biomeLin * 0.85, evalNetherVoidFogLin(viewWorldDir, biomeLin), 0.82);
    vec2 driftUV = (wPos.xz * 0.016) + vec2(uTime * 0.011, -uTime * 0.007);
    float wisp = 0.80 + 0.40 * texture(uCloudWeatherMap, driftUV).a;
    float distRamp = smoothstep(5.0, 28.0, viewDist);
    float kFall = 0.040;
    float y0 = max(uCamPos.y - 31.0, -4.0);
    float kd = kFall * (wPos.y - uCamPos.y);
    float heightInt = (abs(kd) < 1e-3) ? (1.0 - 0.5 * kd) : min((1.0 - exp(-kd)) / kd, 2.0);
    float lavaOpt = max(0.0, 0.013 * wisp * viewDist * exp(-kFall * y0) * heightInt);
    float lavaMist = clamp((1.0 - exp(-lavaOpt)) * distRamp, 0.0, 0.44);
    vec3 lavaGlowCol = mix(voidTarget, vec3(0.32, 0.062, 0.012), 0.62);
    float cavOpt = max(0.0, 0.015 * (0.86 + 0.28 * wisp) * viewDist);
    float cavFog = clamp((1.0 - exp(-cavOpt)) * smoothstep(6.0, 30.0, viewDist), 0.0, 0.72);
    vec3 ashSmokeCol = mix(voidTarget, vec3(0.028, 0.010, 0.010), smoothstep(0.04, 0.55, viewWorldDir.y) * 0.52);

    float emMax = max(colLin.r, max(colLin.g, colLin.b));
    float emMin = min(colLin.r, min(colLin.g, colLin.b));
    float emSat = (emMax - emMin) / max(emMax, 1e-4);
    float lavaKeep = smoothstep(0.26, 0.66, emMax) * smoothstep(0.28, 0.58, emSat);
    float fogAtten = 1.0 - lavaKeep * 0.72;
    vec3 outLin = mix(colLin, ashSmokeCol, cavFog * 0.68 * fogAtten);
    outLin = mix(outLin, lavaGlowCol, lavaMist * 0.56 * fogAtten);
    outLin = mix(outLin, voidTarget, smoothstep(0.12, 0.88, farFog) * (1.0 - lavaKeep * 0.42));
    return outLin;
}

void main() {
    ivec2 texSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix  = texSize - ivec2(1);
    ivec2 pix     = clamp(ivec2(gl_FragCoord.xy), ivec2(0), maxPix);
    vec2  texel   = 1.0 / vec2(texSize);
    vec2  exactUv = (vec2(pix) + 0.5) * texel;

    float depth = texelFetch(uOpaqueDepthTex, pix, 0).r;
    if (depth >= 0.9999) {
        if (uIsNether != 0) {
            vec3 vSky = reconstructViewPos(exactUv, 0.9999);
            vec3 rdW = normalize((uInvViewMat * vec4(vSky, 0.0)).xyz);
            vec3 baseVoid = fastToLinear(texelFetch(uOpaqueColorTex, pix, 0).rgb);
            vec3 voidLin = mix(baseVoid, evalNetherVoidFog(rdW), 0.72);
            vec3 dispVoid = voidLin / (1.0 + max(voidLin - 0.90, vec3(0.0)) * 0.40);
            fragColor = vec4(fastToSrgb(dispVoid), 1.0);
            return;
        }
        discard;
    }

    vec3 rawSrgb = texelFetch(uOpaqueColorTex, pix, 0).rgb;
    vec3 baseSrgb = rawSrgb;
    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = length(vPos);
    float fogFactor = clamp((viewDist - uFogStart) / max(uFogEnd - uFogStart, 1.0), 0.0, 1.0);
    fogFactor = fogFactor * fogFactor * (3.0 - 2.0 * fogFactor);
    float effectFade = 1.0 - fogFactor;
    float desiredDark = max(uNightFactor, uTwilightDark * 0.88);
    float dimFactor = max(desiredDark - uMcVanillaNight * 0.85, 0.0) * uManualSpectrum;
    float manualDayLift = clamp(uMcVanillaNight - desiredDark, 0.0, 1.0) * uManualSpectrum;
    float tfxMaxDist = (uIsNether != 0 || uIsEnd != 0) ? 56.0 : 174.0;
    if (uHasTerrainFx != 0 && effectFade > 0.005 && viewDist < tfxMaxDist) {
        ivec2 fxSizeI = textureSize(uTerrainFxTex, 0);
        ivec2 fxMaxI  = fxSizeI - ivec2(1);
        vec2  fxCoord = exactUv * vec2(fxSizeI) - 0.5;
        vec2  ff      = fract(fxCoord);
        ivec2 fBase   = ivec2(floor(fxCoord));
        float curDepthPack = sqrt(clamp((-vPos.z) * (1.0 / 256.0), 0.0, 1.0));
        vec3  fxSum = vec3(0.0);
        float fxW   = 0.0;
        float bestDelta = 1.0;
        for (int oy = 0; oy <= 1; ++oy) {
            float wy = (oy == 0) ? (1.0 - ff.y) : ff.y;
            for (int ox = 0; ox <= 1; ++ox) {
                float wx = (ox == 0) ? (1.0 - ff.x) : ff.x;
                vec4 tap = texelFetch(uTerrainFxTex, clamp(fBase + ivec2(ox, oy), ivec2(0), fxMaxI), 0);
                float dp = abs(tap.a - curDepthPack);
                bestDelta = min(bestDelta, dp);
                float dw = 1.0 / (1.0 + dp * dp * 14000.0);
                float w  = (wx * wy) * dw;
                fxSum += tap.rgb * w;
                fxW   += w;
            }
        }
        vec3 tfxRgb = (fxW > 1e-4) ? (fxSum / fxW) : vec3(1.0);
        float isTerrainPx = 1.0 - smoothstep(0.010, 0.024, bestDelta);
        vec3 tfxMult = max(mix(vec3(1.0), tfxRgb, uTerrainAoStrength), vec3(uTerrainAoFloor));
        float tfxFade = isTerrainPx * effectFade * (1.0 - manualDayLift * 0.72);
        baseSrgb *= mix(vec3(1.0), tfxMult, tfxFade);
    }
    vec3 baseLin = fastToLinear(baseSrgb);
    vec3 colLin = baseLin;
    float dramaticSky = max(uSunsetFactor, uDuskFactor * (1.0 - uTwilightDark * 0.45)) * (1.0 - uNightFactor * 0.90) * (1.0 - max(uStormDarken, uRainMorph) * 0.92) * (1.0 - uStratusMist * 0.85);
    bool isNether    = (uIsNether != 0);
    bool isEnd       = (uIsEnd != 0);
    bool isOverworld = (!isNether && !isEnd);
    bool needNight   = (isOverworld && dimFactor > 0.01);
    bool needDayLift = (isOverworld && manualDayLift > 0.02);
    bool needSheen = (isOverworld && dramaticSky > 0.02 && viewDist < 68.0 && effectFade > 0.02);
    bool needWet = (isOverworld && uTerrainWetness > 0.015 && viewDist < 54.0 && effectFade > 0.02);
    bool needGi = (uGiEnabled != 0 && effectFade > 0.01 && viewDist < 112.0);
    bool needHaze = ((isNether && viewDist > 4.0) || (isOverworld && uHazeParams0.w > 0.005 && viewDist > 10.0 && effectFade > 0.01));
    bool inLightBounds = (uHasPointLightTex != 0
        && vUv.x >= uLightBounds.x && vUv.x <= uLightBounds.z
        && vUv.y >= uLightBounds.y && vUv.y <= uLightBounds.w);
    bool needCloud = (isOverworld && uHasCloudBuffer != 0 && (uCamPos.y >= uMinCloudY - 14.0 || (uCamPos.y + viewDist * 0.35) >= uMinCloudY - 10.0));
    bool needLights = (inLightBounds && viewDist < ((isNether || isEnd) ? 58.0 : 42.0) && (isNether || isEnd || effectFade > 0.01));
    bool needLightning = (isOverworld && uLightningFlash > 0.005 && effectFade > 0.01);
    if ((uHasTerrainFx == 0 || effectFade <= 0.005 || viewDist >= tfxMaxDist) && !isEnd && !isNether && !needNight && !needDayLift && !needSheen && !needWet && !needGi && !needHaze && !needCloud && !needLights && !needLightning) {
        discard;
    }

    vec3 wPosRel = vec3(0.0);
    vec3 wPos = vec3(0.0);
    vec3 vNorm = vec3(0.0, 0.0, 1.0);
    vec3 wNorm = vec3(0.0, 1.0, 0.0);
    vec3 viewWorldDir = vec3(0.0, 0.0, -1.0);
    vec3 Vw = vec3(0.0, 0.0, 1.0);
    float outdoorMask = 1.0;
    bool isSubmergedBed = false;
    bool isCanopySurf = false;
    float subMask = 0.0;
    vec3 nightGradeLin = vec3(1.0);

    if (isEnd || isNether || needNight || needDayLift || needSheen || needWet || needHaze || needCloud || needLights || needLightning) {
        wPosRel = (uInvViewMat * vec4(vPos, 1.0)).xyz;
        wPos = uCamPos + wPosRel;
        viewWorldDir = wPosRel / max(viewDist, 1e-4);
        Vw = -viewWorldDir;

        if (isOverworld) {
            vec2 hmRel = (wPos.xz - uHeightCenterXZ) / uHeightSpan;
            if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
                vec4 hm = textureLod(uWorldHeightmap, (hmRel + 0.5) + uHeightOriginUv, 0.0);
                if (hm.r > -1500.0) {
                    float effHmR = hm.r;
                    float vHorizLen = length(viewWorldDir.xz);
                    if (vHorizLen > 0.18 && effHmR > wPos.y + 0.25 && !(hm.a > 1.5 && wPos.y <= hm.r + 0.50)) {
                        vec2 camBackXZ = (viewWorldDir.xz / vHorizLen) * 0.26;
                        vec2 hmRelN = (wPos.xz - camBackXZ - uHeightCenterXZ) / uHeightSpan;
                        if (abs(hmRelN.x) < 0.48 && abs(hmRelN.y) < 0.48) {
                            float hmNR = textureLod(uWorldHeightmap, (hmRelN + 0.5) + uHeightOriginUv, 0.0).r;
                            if (hmNR > -1500.0) effHmR = min(effHmR, hmNR);
                        }
                    }
                    outdoorMask = smoothstep(effHmR - 1.35, effHmR - 0.25, wPos.y);
                if (hm.a > 1.5) {
                    subMask = smoothstep(0.18, 0.45, (hm.r + 0.69) - wPos.y);
                    if (wPos.y <= hm.r + 0.69) {
                        outdoorMask = max(outdoorMask, smoothstep(hm.r - 36.0, hm.r - 12.0, wPos.y));
                    }
                    if (wPos.y <= hm.r + 0.50) {
                        isSubmergedBed = true;
                    }
                } else if (hm.a > 0.5 && hm.a < 1.5 && wPos.y > hm.r + 0.5) {
                    isCanopySurf = true;
                }
                }
            }
        }

        bool needNorm = isEnd || isNether
            || (outdoorMask > 0.02 && (needNight || needLightning || (!isSubmergedBed && (needSheen || needWet))));
        if (needNorm) {
            vNorm = reconstructViewNormal(uOpaqueDepthTex, pix, maxPix, exactUv, texel, vPos);
            wNorm = normalize(mat3(uInvViewMat) * vNorm);
        }
        if (needNight) {
            vec3 moonDir = -uSunDir;
            float moonFacing = clamp(dot(wNorm, moonDir) * 0.5 + 0.5, 0.0, 1.0);
            vec3 baseNight = mix(vec3(0.08, 0.12, 0.22), vec3(0.82, 0.86, 0.94), uMcVanillaNight);
            vec3 duskShade = mix(vec3(0.56, 0.38, 0.50), vec3(0.28, 0.22, 0.38), smoothstep(0.20, 0.72, uTwilightDark));
            duskShade = mix(duskShade, vec3(0.92, 0.80, 0.88), uMcVanillaNight);
            vec3 gradeSrgb = mix(duskShade, baseNight, smoothstep(0.45, 0.96, desiredDark));
            gradeSrgb *= mix(0.84, 1.12, moonFacing * outdoorMask) * mix(1.0, 0.65, uStormDarken);
            float selfEmissive = 0.0;
            if (inLightBounds) {
                int lCount = min(uPointLightCount, 24);
                for (int li = 0; li < lCount; ++li) {
                    if (li == uHandLightIdx) continue;
                    float dL = length(wPosRel - uPointLightPos[li].xyz);
                    selfEmissive = max(selfEmissive, 1.0 - smoothstep(0.42, 0.78, dL));
                }
            }
            float dimAmt = dimFactor * (1.0 - selfEmissive) * (1.0 - fogFactor * 0.85);
            vec3 multSrgb = mix(vec3(1.0), gradeSrgb, dimAmt);
            nightGradeLin = fastToLinear(multSrgb);
            colLin *= nightGradeLin;
        }
        if (needDayLift) {
            float rawMax = max(rawSrgb.r, max(rawSrgb.g, rawSrgb.b));
            float nonEmissive = 1.0 - smoothstep(0.28, 0.58, rawMax);
            float liftMask = clamp(manualDayLift * 1.15, 0.0, 1.0) * (0.20 + 0.80 * outdoorMask) * (1.0 - fogFactor * 0.90) * nonEmissive;
            if (liftMask > 0.005) {
                float stormDamp = 1.0 - max(uStormDarken, uRainMorph) * 0.22;
                vec3 liftSrgb = mix(vec3(1.0), vec3(1.85, 1.80, 1.52) * stormDamp, liftMask);
                liftSrgb = mix(liftSrgb, liftSrgb * vec3(1.06, 0.92, 0.80), uSunsetFactor * liftMask * 0.50);
                vec3 liftLin = pow(max(liftSrgb, vec3(1.0)), vec3(2.2));
                colLin *= liftLin;
                nightGradeLin *= liftLin;
            }
        }
        if (isEnd) {
            colLin = applyEndLighting(colLin, wNorm, baseLin);
        } else if (isNether) {
            colLin = applyNetherHellLighting(colLin, wPos, wNorm, baseLin);
        }
    }
    vec3 ptDirect = vec3(0.0);
    float ptScale = 0.0;
    if (needLights) {
        ivec2 plSizeI = textureSize(uPointLightTex, 0);
        ivec2 plMaxI  = plSizeI - ivec2(1);
        vec2  plSizeF = vec2(plSizeI);
        vec2  invPlF  = 1.0 / max(plSizeF, vec2(1.0));
        vec2  plCoord = exactUv * plSizeF - 0.5;
        vec2  pf      = fract(plCoord);
        ivec2 pBase   = ivec2(floor(plCoord));
        vec2  fullSzF = vec2(maxPix + ivec2(1));
        float curLinZ = max(-vPos.z, 0.05);
        float invSigZ = 1.0 / (0.28 + curLinZ * 0.045);

        vec4  plSum = vec4(0.0);
        float plW   = 0.0;
        for (int oy = 0; oy <= 1; ++oy) {
            float wy = (oy == 0) ? (1.0 - pf.y) : pf.y;
            for (int ox = 0; ox <= 1; ++ox) {
                float wx = (ox == 0) ? (1.0 - pf.x) : pf.x;
                ivec2 hPix = clamp(pBase + ivec2(ox, oy), ivec2(0), plMaxI);
                vec2  hUv  = (vec2(hPix) + 0.5) * invPlF;
                float dTap = texelFetch(uOpaqueDepthTex, clamp(ivec2(hUv * fullSzF), ivec2(0), maxPix), 0).r;
                float dz   = (dTap < 0.9999) ? abs(linearDist(dTap) - curLinZ) * invSigZ : 100.0;
                float dw   = 1.0 / (1.0 + dz * dz * 6.0);
                float w    = (wx * wy) * dw;
                plSum += texelFetch(uPointLightTex, hPix, 0) * w;
                plW   += w;
            }
        }
        vec4 plSample = (plW > 1e-4) ? (plSum / plW) : texture(uPointLightTex, exactUv);
        vec3 ptScaled = plSample.rgb;
        float vanillaBlocked = plSample.a;
        if (vanillaBlocked > 0.01 && !isNether) {
            float baseMaxC = max(baseLin.r, max(baseLin.g, baseLin.b));
            float baseMinC = min(baseLin.r, min(baseLin.g, baseLin.b));
            float baseSat = (baseMaxC - baseMinC) / max(baseMaxC, 1e-4);
            float isEmissiveSurf = smoothstep(0.32, 0.58, baseMaxC) * smoothstep(0.30, 0.62, baseSat);
            float caveCarve = isOverworld ? ((1.0 - outdoorMask) * 0.24) : 0.0;
            float vanillaCarveMask = max(uMcVanillaNight * (1.0 - dimFactor) * (1.0 - manualDayLift) * 0.58, caveCarve) * (1.0 - isEmissiveSurf);
            if (vanillaCarveMask > 0.02) {
                colLin *= mix(1.0, 0.68, vanillaBlocked * vanillaCarveMask);
            }
        }
        if (max(ptScaled.r, max(ptScaled.g, ptScaled.b)) > 0.0002) {
            ptDirect = ptScaled;
            ptScale = 1.0;
            float baseLuma = dot(baseLin, vec3(0.2126, 0.7152, 0.0722));
            float nonVoidMask = smoothstep(0.0004, 0.0035, baseLuma);
            float caveGain = isNether
                ? mix(1.32, 0.54, smoothstep(0.015, 0.18, baseLuma))
                : mix(mix(2.6, 0.95, smoothstep(0.010, 0.18, baseLuma)), 0.65, manualDayLift);
            vec3 litAlbedo = isNether ? (mix(baseLin, vec3(baseLuma), 0.22) + vec3(0.003))
                           : (isEnd ? (baseLin + vec3(0.003)) : (baseLin + vec3(0.0015) * nonVoidMask));
            vec3 albedoTerm = mix(litAlbedo * caveGain, (baseLin + vec3(0.002) * nonVoidMask) * 1.30, dimFactor);
            colLin += albedoTerm * ptScaled * nonVoidMask;
        }
    }

    if (needGi) {
        ivec2 giSizeI = textureSize(uGiTex, 0);
        ivec2 giMaxI  = giSizeI - ivec2(1);
        vec2  giCoord = exactUv * vec2(giSizeI) - 0.5;
        vec2  gf      = fract(giCoord);
        ivec2 gBase   = ivec2(floor(giCoord));
        float curGiDepth = sqrt(clamp(viewDist * (1.0 / 256.0), 0.0, 1.0));
        vec3  giSum = vec3(0.0);
        float giW   = 0.0;
        for (int oy = 0; oy <= 1; ++oy) {
            float wy = (oy == 0) ? (1.0 - gf.y) : gf.y;
            for (int ox = 0; ox <= 1; ++ox) {
                float wx = (ox == 0) ? (1.0 - gf.x) : gf.x;
                vec4 tap = texelFetch(uGiTex, clamp(gBase + ivec2(ox, oy), ivec2(0), giMaxI), 0);
                if (tap.a >= 0.999) continue;
                float dp = abs(tap.a - curGiDepth);
                float dw = 1.0 / (1.0 + dp * dp * 12000.0);
                float w  = (wx * wy) * dw;
                giSum += tap.rgb * w;
                giW   += w;
            }
        }
        vec3 giLin = (giW > 1e-4) ? (giSum / giW) : texture(uGiTex, exactUv).rgb;
        vec3 albedoProxy = clamp(colLin * 1.15, vec3(0.0), vec3(0.85));
        float giStrength = isEnd ? (0.16 * effectFade) : isNether
            ? (0.26 * effectFade)
            : (mix(0.42, 0.50, max(uSunsetFactor, uDuskFactor))
                          * mix(1.0, 0.28, max(uNightFactor, uTwilightDark * 0.72))
                          * mix(1.0, 0.22, dimFactor)
                          * effectFade);
        colLin += albedoProxy * giLin * giStrength;
    }

    if (outdoorMask > 0.02) {
        if (needLightning) {
            float upW = 0.32 + 0.68 * clamp(wNorm.y * 0.5 + 0.5, 0.0, 1.0);
            vec3 boltLight = vec3(0.66, 0.78, 1.00) * (uLightningFlash * upW * outdoorMask * effectFade);
            colLin += (baseLin * 0.72 + vec3(0.035, 0.045, 0.065)) * boltLight * 0.85;
        }
        if (needSheen && !isSubmergedBed) {
            float ndv = clamp(dot(wNorm, Vw), 0.0, 1.0);
            float s1 = 1.0 - ndv;
            float s2 = s1 * s1;
            float sheen = (0.12 + 0.88 * (s2 * s2)) * smoothstep(-0.25, 0.55, wNorm.y);
            vec3 sheenCol = mix(vec3(0.32, 0.18, 0.11), vec3(0.26, 0.14, 0.26), uDuskFactor / max(uSunsetFactor + uDuskFactor, 1e-4));
            float shSol = smoothstep(-0.30, 0.72, dot(normalize(wNorm.xz + vec2(1e-5)), normalize(uSunDir.xz + vec2(1e-5))));
            float sheenDistFade = 1.0 - smoothstep(42.0, 68.0, viewDist);
            colLin += sheenCol * (0.28 + 0.72 * colLin) * sheen * mix(1.0, mix(0.25, 1.0, shSol), uDuskFactor) * dramaticSky * outdoorMask * effectFade * sheenDistFade * 0.26;
        }

        if (needWet && !isSubmergedBed) {
            float upFacing = smoothstep(0.68, 0.92, wNorm.y);
            float wetDistFade = (1.0 - smoothstep(32.0, 54.0, viewDist)) * effectFade;
            float rainExp = (upFacing > 0.01 && wetDistFade > 0.01) ? evalRainExposure(wPos) : 0.0;
            float effWet = uTerrainWetness * rainExp;
            float localWet = effWet * wetDistFade;

            if (localWet > 0.01 && upFacing > 0.01) {
                float macroP = texture(uCloudWeatherMap, wPos.xz * 0.075).a;
                float microP = texture(uCloudWeatherMap, wPos.xz * 0.21 + vec2(0.31, 0.17)).g;
                float puddleRaw = macroP * 0.68 + microP * 0.32;
                float puddleEdge = 0.58 - effWet * 0.18;
                float puddleMask = isCanopySurf ? 0.0 : (smoothstep(puddleEdge, puddleEdge + 0.14, puddleRaw)
                                 * smoothstep(0.84, 0.96, wNorm.y));
                float dampRim = isCanopySurf ? 0.0 : smoothstep(puddleEdge - 0.16, puddleEdge + 0.04, puddleRaw);

                // Subtle wet porous darkening (prevents harsh dark blotches under handheld lanterns!)
                float darken = mix(0.14, 0.28, max(puddleMask, dampRim * 0.68)) * localWet * upFacing;
                colLin *= (1.0 - darken);

                float rainDrops = uRainMorph * rainExp;
                vec3 pRip = (puddleMask > 0.05) ? evalOptimPuddleGrad(wPos.xz, viewDist, rainDrops) : vec3(0.0);
                vec2 pGrad = pRip.xy;
                float ringFlash = pRip.z;
                vec3 wetNorm = normalize(mix(wNorm, normalize(vec3(-pGrad.x, 1.0, -pGrad.y)), puddleMask));

                if (puddleMask > 0.10) {
                    vec2 pGradV = (mat3(uViewMat) * vec3(pGrad.x, 0.0, pGrad.y)).xy;
                    ivec2 rPix = clamp(ivec2((exactUv + pGradV * 0.020) * vec2(texSize)), ivec2(0), maxPix);
                    float dRefr = texelFetch(uOpaqueDepthTex, rPix, 0).r;
                    float linDiff = (dRefr < 0.9999) ? abs(linearDist(dRefr) - (-vPos.z)) : 100.0;
                    float refrOk = 1.0 - smoothstep(0.08, 0.35 + (-vPos.z) * 0.025, linDiff);
                    if (refrOk > 0.01) {
                        vec3 refrRaw = fastToLinear(texelFetch(uOpaqueColorTex, rPix, 0).rgb);
                        vec3 refrLit = refrRaw * nightGradeLin;
                        if (ptScale > 0.01) {
                            float refrLuma = dot(refrRaw, vec3(0.2126, 0.7152, 0.0722));
                            float refrNonVoid = smoothstep(0.0004, 0.0035, refrLuma);
                            vec3 refrAlb = mix(refrRaw * mix(2.6, 0.95, smoothstep(0.010, 0.18, refrLuma)), refrRaw * 1.30, dimFactor);
                            refrLit += refrAlb * ptDirect * ptScale * refrNonVoid;
                        }
                        colLin = mix(colLin, refrLit * (1.0 - darken), puddleMask * refrOk * 0.72);
                    }
                    float puddleDepth = 0.05 + 0.16 * puddleMask;
                    vec3 puddleTrans = exp(-SIGMA_ABS * puddleDepth);
                    vec3 puddleTint = vec3(0.014, 0.042, 0.058) * mix(0.08, 1.0, 1.0 - uNightFactor * 0.92) * mix(1.0, 0.58, uStormDarken);
                    colLin = mix(colLin, colLin * puddleTrans + puddleTint * (1.0 - puddleTrans), puddleMask * 0.65);
                }

                float NdotV = clamp(dot(wetNorm, Vw), 0.01, 1.0);
                float f1 = 1.0 - NdotV; float f2 = f1 * f1;
                float fresnel = 0.02 + 0.98 * (f2 * f2 * f1);

                vec4 ssr = vec4(0.0);
                if (puddleMask > 0.10) {
                    vec3 reflWorldP = reflect(viewWorldDir, wetNorm);
                    if (reflWorldP.y < 0.002) {
                        reflWorldP.y = abs(reflWorldP.y) * 0.35 + 0.002;
                        reflWorldP = normalize(reflWorldP);
                    }
                    vec3 vRefl = normalize((uViewMat * vec4(reflWorldP, 0.0)).xyz);
                    ssr = tracePuddleSSR(vPos, vRefl, wPos.y);
                    float ssrMax = max(ssr.r, max(ssr.g, ssr.b));
                    float ssrMin = min(ssr.r, min(ssr.g, ssr.b));
                    float ssrSat = (ssrMax - ssrMin) / max(ssrMax, 1e-4);
                    float ssrEmissive = smoothstep(0.42, 0.84, ssrMax) * smoothstep(0.18, 0.52, ssrSat);
                    float ssrBright = smoothstep(0.18, 0.55, ssrMax);
                    vec3 ssrGrade = min(nightGradeLin, vec3(1.0)) + min(max(nightGradeLin - vec3(1.0), vec3(0.0)), vec3(2.8)) * (1.0 - ssrBright);
                    ssr.rgb *= mix(ssrGrade, vec3(1.0), ssrEmissive);
                }
                vec3 reflLin = ssr.rgb;
                if (ssr.a < 0.99) {
                    vec3 reflWorld = reflect(viewWorldDir, wetNorm);
                    vec3 skyRefl = evalSkyReflectionLinear(reflWorld, wPos);
                    reflLin = mix(skyRefl, ssr.rgb, ssr.a);
                }

                // Physical straight-down Fresnel (F0=0.03 instead of 0.16) keeps straight-down puddles clean!
                float puddleRefl = mix(0.03, 0.92, fresnel);
                float dampRefl   = mix(0.02, 0.28, fresnel);
                float reflAmt = localWet * upFacing * mix(dampRefl, puddleRefl, puddleMask);
                colLin = mix(colLin, reflLin, clamp(reflAmt, 0.0, 0.92));

                if (ringFlash > 0.01) {
                    float skyLuma = mix(0.065, 0.014, uNightFactor) * mix(1.0, 0.65, uStormDarken);
                    vec3 ringTint = vec3(0.76, 0.85, 0.96) * skyLuma + ptDirect * ptScale * 0.18;
                    colLin += ringTint * ringFlash * puddleMask * localWet;
                }

                // Warm GGX point-light specular reflections on rain-slick ground & puddle ripples!
                if (needLights && ptScale > 0.01) {
                    float wetRough = mix(0.32, 0.08, puddleMask);
                    float wa2 = wetRough * wetRough;
                    vec3 ptWetSpec = vec3(0.0);
                    int lCount = min(uPointLightCount, 24);
                    for (int li = 0; li < lCount; ++li) {
                        vec3 toL = uPointLightPos[li].xyz - wPosRel;
                        float d2 = dot(toL, toL);
                        float maxR = uPointLightPos[li].w * 1.65;
                        if (d2 >= maxR * maxR || d2 < 0.04 || toL.y <= 0.02) continue;
                        float d = sqrt(d2);
                        vec3 Ldir = toL / d;
                        vec3 Hp = normalize(Ldir + Vw);
                        float nh = max(dot(wetNorm, Hp), 0.0);
                        float den = nh * nh * (wa2 - 1.0) + 1.0;
                        float ggx = min((wa2 / max(PI * den * den, 1e-4)) * 0.045, 0.90);
                        float att = (1.0 - smoothstep(0.0, maxR, d)) / (1.0 + d2 * 0.28);
                        ptWetSpec += uPointLightCol[li].rgb * uPointLightCol[li].w * ggx * att;
                    }
                    colLin += ptWetSpec * (0.35 + 0.65 * fresnel) * localWet * upFacing * ptScale;
                }

                vec3 sun = uSunDir;
                float cloudVis = sampleCloudShadow(wPos, sun);
                float sunVis = smoothstep(0.02, 0.16, sun.y) * (1.0 - uNightFactor * 0.96) * (1.0 - uStormDarken * 0.90) * cloudVis;
                if (sunVis > 0.01) {
                    vec3 H = normalize(sun + Vw);
                    float NdotH = max(dot(wetNorm, H), 0.0);
                    float rough = mix(0.18, 0.036, puddleMask);
                    float a2 = rough * rough;
                    float den = NdotH * NdotH * (a2 - 1.0) + 1.0;
                    float spec = min((a2 / max(PI * den * den, 1e-4)) * sunVis * 0.06, 0.85) * fresnel;
                    colLin += uSunLin * spec * localWet * upFacing;
                }
            }
        }
    }

    if (needHaze) {
        if (isNether) {
            colLin = applyNetherAtmosphere(colLin, wPos, viewWorldDir, viewDist, 1.0 - effectFade);
        } else {
            float hazeOutdoor = max(outdoorMask, uCamOutdoor * smoothstep(10.0, 26.0, viewDist) * 0.92);
            float bedHazeKeep = (uWaterPassActive != 0) ? (1.0 - subMask) : 1.0;
            float finalHazeMask = hazeOutdoor * effectFade * bedHazeKeep;
            if (finalHazeMask > 0.01) {
                colLin = applyAtmosphericHaze(colLin, wPos, viewWorldDir, viewDist, finalHazeMask);
            }
        }
    }

    // Stage 3B: Depth-aware foreground cloud-mountain intersection (linear HDR, zero tree/peak halo!)
    if (needCloud && (uCamPos.y >= uMinCloudY - 8.0 || wPos.y >= uMinCloudY - 8.0)) {
        vec2 cSize = max(vec2(textureSize(uCloudBuffer2D, 0)), vec2(1.0));
        vec2 cTexel = 1.0 / cSize;
        vec2 cPos = exactUv * cSize - 0.5;
        vec2 cBase = floor(cPos);
        vec2 cf = fract(cPos);

        vec4 cAccum = vec4(0.0);
        float wSum = 0.0;
        for (int cy = 0; cy <= 1; ++cy) {
            for (int cx = 0; cx <= 1; ++cx) {
                vec2 sUv = clamp((cBase + vec2(float(cx), float(cy)) + 0.5) * cTexel, vec2(0.001), vec2(0.999));
                float sD = textureLod(uOpaqueDepthTex, sUv, 0.0).r;
                if (sD >= 0.9999) continue; // Reject sky texels completely (eliminates silhouette halos)
                float sLin = linearDist(sD);
                float relZ = abs(sLin - (-vPos.z)) / max(-vPos.z, 1.0);
                float dw = exp(-relZ * 18.0);
                float bw = (cx == 0 ? (1.0 - cf.x) : cf.x) * (cy == 0 ? (1.0 - cf.y) : cf.y);
                float w = bw * dw;
                cAccum += textureLod(uCloudBuffer2D, sUv, 0.0) * w;
                wSum += w;
            }
        }
        if (wSum > 1e-4) {
            vec4 fgCloud = cAccum / wSum;
            if (fgCloud.a < 0.996) {
                float cExp = mix(0.94, 1.04, uNightFactor);
                float cAlpha = max(1.0 - fgCloud.a, 1e-4);
                vec3 mappedCloud = acesFilm((fgCloud.rgb / cAlpha) * cExp) * cAlpha;
                colLin = colLin * fgCloud.a + mappedCloud;
            }
        }
    }

    vec3 dispLin = colLin / (1.0 + max(colLin - 0.90, vec3(0.0)) * 0.40);
    fragColor = vec4(pow(clamp(dispLin, 1e-7, 1.0), vec3(1.0 / 2.2)), 1.0);
}