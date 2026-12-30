#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSceneColorTex;
uniform sampler2D uBloomTex;
uniform sampler2D uGodrayTex;
uniform sampler2D uSceneDepthTex;
uniform sampler2D uHaloTex;

uniform mat4 uInvProj;
uniform mat4 uInvViewMat;
uniform vec3 uCamPos;
uniform float uTime;
uniform vec2 uDepthLin;
uniform vec2  uFullInvRes;
uniform float uBloomStrength;
uniform float uGodrayStrength;
uniform float uSharpenStrength;
uniform int uIsNether;
uniform int uIsEnd;
uniform int uHasSceneDepth;
uniform int uHasHaloTex;
uniform vec4 uLightBounds;
uniform float uLightningFlash;
uniform float uLightningBoltVis;
uniform float uLightningSeed;
uniform vec3  uLightningViewDir;

#include "common/math.glsl"
#include "common/depth.glsl"

vec3 applyCAS(vec2 uv) {
    vec3 c = texture(uSceneColorTex, uv).rgb;
    if (uSharpenStrength <= 0.005) return c;

    vec3 n = texture(uSceneColorTex, clamp(uv + vec2(0.0,  uFullInvRes.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 s = texture(uSceneColorTex, clamp(uv + vec2(0.0, -uFullInvRes.y), vec2(0.001), vec2(0.999))).rgb;
    vec3 e = texture(uSceneColorTex, clamp(uv + vec2( uFullInvRes.x, 0.0), vec2(0.001), vec2(0.999))).rgb;
    vec3 w = texture(uSceneColorTex, clamp(uv + vec2(-uFullInvRes.x, 0.0), vec2(0.001), vec2(0.999))).rgb;

    vec3 minC = min(c, min(min(n, s), min(e, w)));
    vec3 maxC = max(c, max(max(n, s), max(e, w)));
    float minL = dot(minC, vec3(0.299, 0.587, 0.114));
    float maxL = dot(maxC, vec3(0.299, 0.587, 0.114));
    float darkGate = smoothstep(0.025, 0.10, minL);
    float amp = sqrt(clamp(min(minL, 1.0 - maxL) / max(maxL, 1e-4), 0.0, 1.0));
    float weight = amp * (-0.16 * uSharpenStrength * darkGate);
    return clamp((c + (n + s + e + w) * weight) / max(1.0 + 4.0 * weight, 0.25), minC, maxC);
}

vec3 hash33N(vec3 p) {
    p = fract(p * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.xxy + p.yxx) * p.zyx);
}

void evalNetherEmbers(vec3 rdW, float sceneDist, out vec3 emberAdd, out float ashDim) {
    emberAdd = vec3(0.0);
    ashDim = 0.0;
    const float shellD[3] = float[3](4.8, 10.0, 18.5);
    const float cellSc[3] = float[3](1.95, 1.35, 0.85);
    const float speeds[3] = float[3](2.70, 2.05, 1.50);
    for (int i = 0; i < 3; ++i) {
        if (sceneDist <= shellD[i] + 0.35) continue;
        float vis = smoothstep(shellD[i] + 0.35, shellD[i] + 2.4, sceneDist);
        vec3 wp = uCamPos + rdW * shellD[i];
        float turbX = sin(wp.y * 0.85 + uTime * 1.9 + float(i) * 2.4) * 0.28;
        float turbZ = cos(wp.y * 0.75 + uTime * 1.6 + float(i) * 1.3) * 0.28;
        vec3 pEmber = vec3(
            wp.x - uTime * 0.85 + turbX,
            wp.y - uTime * speeds[i],
            wp.z + uTime * 0.32 + turbZ
        ) * cellSc[i];
        vec3 id = floor(pEmber);
        vec3 f  = fract(pEmber) - 0.5;
        vec3 h  = hash33N(id + float(i) * 19.7);
        if (h.z > 0.945) {
            vec3 off = (h - 0.5) * 0.68;
            vec3 df = f - off;
            df.y *= 0.26;
            df.x -= df.y * 0.28;
            float d2 = dot(df, df);
            float core = exp(-d2 * (i == 0 ? 1100.0 : (i == 1 ? 900.0 : 720.0)));
            float crk1 = sin(uTime * (11.0 + h.x * 13.0) + h.y * 47.0);
            float crk2 = sin(uTime * (23.0 + h.y * 17.0) + h.x * 31.0);
            float crkT = clamp(0.5 + 0.35 * crk1 + 0.25 * crk2, 0.0, 1.0);
            float crackle = 0.22 + 0.78 * (crkT * crkT);
            vec3 eCol = mix(vec3(0.95, 0.11, 0.012), vec3(1.00, 0.38, 0.04), h.x * h.x);
            float layerGain = (i == 0) ? 1.05 : ((i == 1) ? 0.72 : 0.45);
            emberAdd += eCol * core * crackle * vis * layerGain;
        } else if (h.z < 0.065) {
            vec3 off = (h - 0.5) * 0.68;
            vec3 df = f - off;
            df.y *= 0.55;
            float d2 = dot(df, df);
            ashDim = max(ashDim, exp(-d2 * 420.0) * vis * 0.38);
        }
    }
}

void main() {
    float depth = (uHasSceneDepth != 0) ? texture(uSceneDepthTex, vUv).r : 0.0;
    bool hasGeom = (uHasSceneDepth == 0) || (depth < 0.99975);
    vec2 sampleUv = vUv;
    vec3 rdWorldNether = vec3(0.0);
    float netherSceneDist = 96.0;
    if (uIsNether != 0) {
        vec3 vPosN = reconstructViewPos(vUv, min(depth, 0.9999));
        float vLen2N = max(dot(vPosN, vPosN), 1e-8);
        float invVLenN = inversesqrt(vLen2N);
        netherSceneDist = hasGeom ? (vLen2N * invVLenN) : 96.0;
        rdWorldNether = normalize(mat3(uInvViewMat) * (vPosN * invVLenN));
        if (uHasSceneDepth != 0 && hasGeom && netherSceneDist > 10.0 && rdWorldNether.y < 0.16) {
            float heatMask = smoothstep(10.0, 34.0, netherSceneDist) * smoothstep(0.16, -0.18, rdWorldNether.y);
            float wx = sin(vUv.y * 92.0 - uTime * 5.0 + vUv.x * 24.0) * cos(vUv.y * 44.0 - uTime * 3.4 - vUv.x * 18.0);
            float wy = cos(vUv.y * 76.0 - uTime * 4.4 - vUv.x * 20.0);
            vec2 heatOff = vec2(wx, wy * 0.55) * (0.00135 * heatMask);
            vec2 candUv = clamp(vUv + heatOff, vec2(0.002), vec2(0.998));
            float candD = texture(uSceneDepthTex, candUv).r;
            if (candD < 0.99975 && linearDist(candD) > linearDist(depth) * 0.82) {
                sampleUv = candUv;
            }
        }
    }
    vec3 baseSrgb = hasGeom ? applyCAS(sampleUv) : texture(uSceneColorTex, sampleUv).rgb;
    vec3 colLin = fastToLinear(baseSrgb);

    vec3 rays = (uGodrayStrength > 0.005) ? texture(uGodrayTex, vUv).rgb : vec3(0.0);
    vec3 bloom = (uBloomStrength > 0.005) ? texture(uBloomTex, vUv).rgb : vec3(0.0);
    vec3 lanternHaze = (uHasHaloTex != 0
        && vUv.x >= uLightBounds.x && vUv.x <= uLightBounds.z
        && vUv.y >= uLightBounds.y && vUv.y <= uLightBounds.w)
        ? texture(uHaloTex, vUv).rgb
        : vec3(0.0);

    vec3 thunderSky = vec3(0.0);
    if (!hasGeom && uIsNether == 0 && uIsEnd == 0 && uLightningFlash > 0.005) {
        vec3 rdV = normalize(reconstructViewPos(vUv, 0.9999));
        vec3 lDir = normalize(uLightningViewDir);
        float cosL = dot(rdV, lDir);
        float cL = max(cosL, 0.0);
        float cL2 = cL * cL;
        float cL4 = cL2 * cL2;
        float cL8 = cL4 * cL4;
        float sheetCone = cL2 * cL;
        float coreCone  = cL8 * cL4 * cL2;
        vec3 elecCol = vec3(0.68, 0.82, 1.00);
        thunderSky += (elecCol * (0.08 + 0.42 * sheetCone + 0.55 * coreCone) + colLin * (0.85 + 1.80 * sheetCone)) * uLightningFlash;

        if (uLightningBoltVis > 0.01 && cosL > 0.68) {
            vec3 refUp = (abs(lDir.y) < 0.96) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
            vec3 lRight = normalize(cross(lDir, refUp));
            vec3 lUp    = cross(lRight, lDir);
            vec3 dProj  = rdV / max(cosL, 0.1) - lDir;
            float bx = dot(dProj, lRight);
            float by = dot(dProj, lUp);
            if (by < 0.08 && by > -0.44 && abs(bx) < 0.24) {
                float t = clamp((0.06 - by) / 0.48, 0.0, 1.0);
                float seg = t * 14.0;
                float s0 = floor(seg);
                float sf = fract(seg);
                float h0 = fract(sin((s0 + uLightningSeed) * 127.1) * 43758.5453) - 0.5;
                float h1 = fract(sin((s0 + 1.0 + uLightningSeed) * 127.1) * 43758.5453) - 0.5;
                float jag = mix(h0, h1, sf) * 0.032 + sin(t * 21.0 + uLightningSeed * 3.1) * 0.018;
                float mainDist = abs(bx - jag);
                float topFade = smoothstep(0.0, 0.14, t);
                float botFade = smoothstep(1.0, 0.86, t);
                float boltCore = exp(-mainDist * 420.0) * 2.4 + exp(-mainDist * 75.0) * 0.55;

                float branchStart = 0.22 + fract(uLightningSeed * 0.37) * 0.32;
                float branchCore = 0.0;
                if (t > branchStart) {
                    float bt = (t - branchStart) / max(1.0 - branchStart, 0.1);
                    float bSide = (fract(uLightningSeed * 0.73) > 0.5) ? 1.0 : -1.0;
                    float bSeg = bt * 9.0;
                    float bs0 = floor(bSeg);
                    float bh0 = fract(sin((bs0 + uLightningSeed * 2.3) * 91.7) * 29134.1) - 0.5;
                    float bh1 = fract(sin((bs0 + 1.0 + uLightningSeed * 2.3) * 91.7) * 29134.1) - 0.5;
                    float bJag = jag + bSide * bt * 0.11 + mix(bh0, bh1, fract(bSeg)) * 0.022;
                    float bDist = abs(bx - bJag);
                    branchCore = (exp(-bDist * 520.0) * 1.4 + exp(-bDist * 95.0) * 0.30) * (1.0 - smoothstep(0.45, 0.95, bt));
                }
                thunderSky += mix(vec3(0.62, 0.78, 1.00), vec3(1.00, 0.99, 1.00), 0.65)
                            * (boltCore + branchCore) * topFade * botFade * uLightningBoltVis;
            }
        }
    }

    vec3 netherEmbers = vec3(0.0);
    if (uIsNether != 0) {
        float ashDim = 0.0;
        evalNetherEmbers(rdWorldNether, netherSceneDist, netherEmbers, ashDim);
        colLin *= (1.0 - ashDim);
    }

    vec3 energy = bloom * uBloomStrength + rays * uGodrayStrength + lanternHaze + thunderSky + netherEmbers;
    colLin += energy * (1.0 / (1.0 + colLin * 0.42));

    vec3 over = max(colLin - vec3(0.96), vec3(0.0));
    vec3 dispLin = min(colLin, vec3(0.96)) + over / (vec3(1.0) + over * 1.35);
    fragColor = vec4(fastToSrgb(dispLin), 1.0);
}