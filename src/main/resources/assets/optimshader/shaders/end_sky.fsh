#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform mat4      uInvProj;
uniform mat4      uInvViewMat;
uniform float uZoomFactor;
uniform float uVolFade;
uniform int uVisibleMask;
uniform int       uHasCliffsWide;
uniform int       uHasCliffsCore;
uniform int       uHasCarinaDetail;
uniform int       uHasMysticWide;
uniform int       uHasMysticDetail;
uniform int       uHasGemDetail;
uniform int       uHasHomunculusDetail;

uniform sampler3D uVolCarina;
uniform sampler3D uVolNoise;
uniform sampler2D uCliffsWide;
uniform sampler2D uCliffsCore;
uniform sampler2D uCarinaDetail;
uniform sampler2D uMysticWide;
uniform sampler2D uMysticDetail;
uniform sampler2D uGemDetail;
uniform sampler2D uHomunculusDetail;

#include "common/math.glsl"

vec2 intersectAABB(vec3 ro, vec3 rd, vec3 bMin, vec3 bMax) {
    vec3 safeRd = mix(rd, mix(vec3(-1e-6), vec3(1e-6), greaterThanEqual(rd, vec3(0.0))), lessThan(abs(rd), vec3(1e-6)));
    vec3 invD = 1.0 / safeRd;
    vec3 t0 = (bMin - ro) * invD;
    vec3 t1 = (bMax - ro) * invD;
    vec3 tMin = min(t0, t1);
    vec3 tMax = max(t0, t1);
    float tNear = max(max(tMin.x, tMin.y), max(tMin.z, 0.0));
    float tFar  = min(min(tMax.x, tMax.y), tMax.z);
    return vec2(tNear, tFar);
}

float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float r = inversesqrt(max(1.0 + g2 - 2.0 * g * cosTheta, 1e-4));
    return (1.0 - g2) * (r * r * r) * (0.25 / PI);
}

float erodeDensity(float d, float erodeNoise, float strength) {
    float cut = strength * (1.0 - erodeNoise);
    return clamp((d - cut) / max(1.0 - cut, 0.08), 0.0, 1.0);
}

vec3 sampleMarchNoise(vec3 p, float baseFreq) {
    vec4 n0 = textureLod(uVolNoise, p * baseFreq, 0.0);
    vec4 n1 = textureLod(uVolNoise, p * (baseFreq * 2.05) + vec3(0.37, 0.19, 0.53), 0.0);
    float fbm   = (n0.r * 0.60 + n0.g * 0.40) * 0.68 + (n1.r * 0.50 + n1.g * 0.50) * 0.32;
    float ridge = n0.b * 0.58 + n1.b * 0.42;
    float erode = n0.g * 0.62 + n1.g * 0.38;
    return vec3(fbm, ridge, erode);
}

#include "common/end_common.glsl"

void renderMysticMountain(vec3 rd, float zoom, inout vec3 accum, inout float T) {
    if (T < 0.015 || (uHasMysticWide == 0 && uHasMysticDetail == 0)) return;
    vec3 center = vec3(69.52, -23.82, 147.73);
    vec3 fwd    = normalize(center);
    float denom = dot(rd, fwd);
    if (denom <= 0.5) return;

    vec3 right = normalize(cross(fwd, vec3(0.0, 1.0, 0.0)));
    vec3 up    = cross(right, fwd);
    vec3 rel   = rd * (dot(center, fwd) / denom) - center;

    vec3  wideLin = vec3(0.0);
    float wideA   = 0.0;
    if (uHasMysticWide != 0) {
        vec2 wuv = vec2(dot(rel, right) / 28.0 + 0.5, 0.5 - dot(rel, up) / 22.0);
        if (wuv.x > 0.005 && wuv.x < 0.995 && wuv.y > 0.005 && wuv.y < 0.995) {
            vec4 wt = sampleSharpened2D(uMysticWide, wuv, zoom, 0.45);
            wideLin = max(pow(max(wt.rgb, vec3(1e-5)), vec3(2.2)) - vec3(0.008), vec3(0.0));
            wideA   = wt.a * smoothstep(0.42, 0.16, length(wuv - 0.5));
        }
    }

    vec3  coreLin = vec3(0.0);
    float coreA   = 0.0;
    if (uHasMysticDetail != 0) {
        vec2 muv = vec2(dot(rel, right) / 10.0 + 0.5, 0.5 - dot(rel, up) / 10.0);
        if (muv.x > 0.005 && muv.x < 0.995 && muv.y > 0.005 && muv.y < 0.995) {
            vec4 mt = sampleSharpened2D(uMysticDetail, muv, zoom, 0.55);
            coreLin = max(pow(max(mt.rgb, vec3(1e-5)), vec3(2.2)) - vec3(0.007), vec3(0.0));
            coreA   = mt.a * smoothstep(0.47, 0.14, length(muv - 0.5));
        }
    }
    float mysA = max(wideA, coreA);
    if (mysA <= 0.002) return;
    float cbRaw = smoothstep(0.0, 0.92, coreA);
    float coreBlend = (cbRaw > 1e-5) ? pow(cbRaw, 1.35) : 0.0;
    vec3 mysLin  = mix(wideLin, coreLin, coreBlend);
    float mysLum = dot(mysLin, vec3(0.2126, 0.7152, 0.0722));
    float innerSolid = smoothstep(0.35, 0.80, coreA);
    float emitWeight = smoothstep(0.006, 0.08, mysLum);
    float opacity    = clamp(innerSolid * 0.80 + wideA * emitWeight * 0.35, 0.0, 0.90);

    accum += T * mysLin * mysA * mix(0.95, 1.15, smoothstep(0.25, 1.15, zoom));
    T *= (1.0 - opacity);
}

void renderEtaCarinaeHomunculus(vec3 rd, float zoom, inout vec3 accum, inout float T) {
    if (T < 0.015 || uHasHomunculusDetail == 0) return;
    vec3 center = vec3(8.30, 40.44, 190.07);
    vec3 fwd    = normalize(center);
    float denom = dot(rd, fwd);
    if (denom <= 0.5) return;

    vec3 right = normalize(cross(fwd, vec3(0.0, 1.0, 0.0)));
    vec3 up    = cross(right, fwd);
    vec3 rel   = rd * (dot(center, fwd) / denom) - center;
    vec2 huv   = vec2(dot(rel, right) / 2.2 + 0.5, 0.5 - dot(rel, up) / 2.2);
    if (huv.x > 0.01 && huv.x < 0.99 && huv.y > 0.01 && huv.y < 0.99) {
        vec4 ht = sampleSharpened2D(uHomunculusDetail, huv, zoom, 0.55);
        float ha = ht.a * smoothstep(0.49, 0.32, length(huv - 0.5));
        if (ha > 0.002) {
            vec3 hLin = pow(max(ht.rgb, vec3(1e-5)), vec3(2.2));
            float blueExcess = max(hLin.b - max(hLin.r, hLin.g) * 1.15, 0.0);
            hLin.b -= blueExcess * 0.35;
            accum += T * hLin * ha * 1.15;
            T *= (1.0 - ha * 0.65);
        }
    }
}

void main() {
    vec2 ndc  = vUv * 2.0 - 1.0;
    vec4 vMid = uInvProj * vec4(ndc, 0.0, 1.0);
    vec4 vFar = uInvProj * vec4(ndc, 1.0, 1.0);
    vec3 vDir = normalize((vFar.xyz / vFar.w) - (vMid.xyz / vMid.w));
    vec3 rd   = normalize(mat3(uInvViewMat) * vDir);

    float zoom = clamp(uZoomFactor, 0.0, 1.5);
    vec3 accum = vec3(0.0);
    float T    = 1.0;

    // ------------------------------------------------------------------------
    // CASCADE 1: Dual-Tier Cosmic Cliffs + Wide Gum 31 Cavern (-Z, Solid Dust!)
    // ------------------------------------------------------------------------
    if ((uVisibleMask & 1) != 0 && (uHasCliffsWide != 0 || uHasCliffsCore != 0) && rd.z < -0.15) {
        vec3 pPlane = rd * (-14.82 / rd.z);
        vec3  cliffsLin  = vec3(0.0);
        float cliffsMask = 0.0;

        vec2  wuv       = vec2((pPlane.x / 38.0) + 0.5, 0.5 - ((pPlane.y - 2.35) / 22.0));
        vec2  cuv       = vec2((pPlane.x / 16.10) + 0.5, 0.5 - ((pPlane.y - 2.35) / 9.33));
        float coreEdge  = 0.0;
        vec3  coreLin   = vec3(0.0);
        if (uHasCliffsCore != 0 && cuv.x > 0.01 && cuv.x < 0.99 && cuv.y > 0.01 && cuv.y < 0.99) {
            vec4 ct = sampleSharpened2D(uCliffsCore, cuv, zoom, 0.35);
            coreLin  = pow(max(ct.rgb, vec3(1e-5)), vec3(2.2));
            coreEdge = smoothstep(0.01, 0.14, cuv.x) * smoothstep(0.99, 0.86, cuv.x)
                     * smoothstep(0.01, 0.14, cuv.y) * smoothstep(0.99, 0.86, cuv.y);
        }

        vec3  wideLowLin = vec3(0.0);
        if (uHasCliffsWide != 0 && wuv.x > 0.005 && wuv.x < 0.995 && wuv.y > 0.005 && wuv.y < 0.995) {
            // Prefilter outer Roman skirt (outside 4K JWST core) to eliminate speckled dots & Telea pinholes
            float skirtMip = mix(1.75, 0.0, coreEdge);
            vec2 ts = exp2(skirtMip) / max(vec2(textureSize(uCliffsWide, 0)), vec2(1.0));
            vec4 c0 = textureLod(uCliffsWide, wuv, skirtMip);
            vec4 wt = c0;
            if (coreEdge < 0.98) {
                vec4 c1 = textureLod(uCliffsWide, wuv + vec2( ts.x, 0.0), skirtMip);
                vec4 c2 = textureLod(uCliffsWide, wuv + vec2(-ts.x, 0.0), skirtMip);
                vec4 c3 = textureLod(uCliffsWide, wuv + vec2(0.0,  ts.y), skirtMip);
                vec4 c4 = textureLod(uCliffsWide, wuv + vec2(0.0, -ts.y), skirtMip);
                vec4 smoothTap = c0 * 0.40 + (c1 + c2 + c3 + c4) * 0.15;
                wt = mix(smoothTap, c0, coreEdge);
            }
            cliffsLin  = pow(max(wt.rgb, vec3(1e-5)), vec3(2.2));
            cliffsMask = wt.a;
            // Low-frequency mip drives opacity smoothly (zero threshold-dithering on noisy outer edge!)
            vec4 wLow  = textureLod(uCliffsWide, wuv, 3.2);
            wideLowLin = pow(max(wLow.rgb, vec3(1e-5)), vec3(2.2));
            cliffsMask = mix(min(cliffsMask, wLow.a * 1.08), cliffsMask, coreEdge);
        }

        if (uHasCliffsCore != 0 && coreEdge > 0.001) {
            if (uHasCliffsWide != 0) {
                cliffsLin = mix(cliffsLin, coreLin, coreEdge * smoothstep(0.05, 0.35, cliffsMask));
            } else {
                cliffsLin  = coreLin;
                cliffsMask = coreEdge;
                wideLowLin = coreLin;
            }
        }

        if (cliffsMask > 0.002) {
            float blueExcess = max(cliffsLin.b - max(cliffsLin.r, cliffsLin.g) * 1.15, 0.0);
            cliffsLin.b -= blueExcess * 0.30;

            // Remove muddy olive-green fringe strictly on the faint outer Roman skirt
            float skirtWeight = (1.0 - coreEdge) * (1.0 - smoothstep(0.10, 0.65, cliffsMask));
            float greenMud    = max(cliffsLin.g - cliffsLin.r * 0.82, 0.0);
            cliffsLin.g      -= greenMud * skirtWeight * 0.55;

            vec3 hd92206 = vec3(-4.48, 5.23, -4.98);
            float uvGlow = 0.82 + 0.32 * hgPhase(dot(rd, normalize(hd92206 - pPlane)), 0.32);
        float sARaw = smoothstep(0.02, 0.94, cliffsMask);
        float softA = (sARaw > 1e-5) ? pow(sARaw, 1.38) : 0.0;

            // Smooth low-frequency opacity gating (eliminates noisy edge dither completely)
            vec3 opLin        = mix(wideLowLin, cliffsLin, coreEdge);
            float isBlueGas   = smoothstep(0.0, 0.045, opLin.b - max(opLin.r, opLin.g) * 1.02)
                              * smoothstep(1.6, 3.6, pPlane.y);
            float isUpperVoid = smoothstep(3.0, 5.6, pPlane.y)
                              * (1.0 - smoothstep(0.004, 0.065, opLin.r));
            float translucent = clamp(max(isBlueGas * 0.76, isUpperVoid * 0.86), 0.0, 0.88);
            float opacity     = clamp(softA * mix(0.98, 0.14, translucent), 0.0, 0.98);

            float zCon = mix(1.06, 1.26, smoothstep(0.25, 1.15, zoom));
            vec3 cliffsOut = pow(max(cliffsLin, vec3(1e-6)), vec3(1.05)) * zCon * uvGlow;
            accum += T * cliffsOut * softA;
            T *= (1.0 - opacity);
        }
    }

    // ------------------------------------------------------------------------
    // Pre-sample Clean Starless Great Carina (+Z) & Gem Cluster Veil (NE)
    // ------------------------------------------------------------------------
    vec3  carLin  = vec3(0.0);
    float carMask = 0.0;
    float carLuma = 0.0;
    if (uHasCarinaDetail != 0 && (uVisibleMask & 2) != 0 && rd.z > 0.15) {
        vec3 C4     = vec3(-6.74, 27.14, 193.00);
        vec3 fwd4   = normalize(C4);
        float denom = dot(rd, fwd4);
        if (denom > 0.25) {
            vec3 right0 = normalize(cross(fwd4, vec3(0.0, 1.0, 0.0)));
            vec3 up0    = cross(right0, fwd4);
            float ct4   = cos(radians(34.0));
            float st4   = sin(radians(34.0));
            vec3 right4 = right0 * ct4 + up0 * st4;
            vec3 up4    = -right0 * st4 + up0 * ct4;

            vec3 rel = rd * (dot(C4, fwd4) / denom) - C4;
            vec2 cuv = vec2(dot(rel, right4) / 210.0 + 0.5, 0.5 - dot(rel, up4) / 165.0);
            if (cuv.x > 0.005 && cuv.x < 0.995 && cuv.y > 0.005 && cuv.y < 0.995) {
                vec4 ctex = sampleSharpened2D(uCarinaDetail, cuv, zoom, 0.60);
                carLin  = pow(max(ctex.rgb, vec3(1e-5)), vec3(2.2));
                carLuma = dot(carLin, vec3(0.2126, 0.7152, 0.0722));
                carMask = ctex.a * smoothstep(0.49, 0.22, length(cuv - 0.5));
            }
        }
    }

    vec3  gemLin  = vec3(0.0);
    float gemMask = 0.0;
    if (uHasGemDetail != 0 && (uVisibleMask & 2) != 0 && rd.z < -0.10) {
        vec3 C2     = vec3(60.45, 37.42, -58.39);
        vec3 fwd2   = normalize(C2);
        float denom = dot(rd, fwd2);
        if (denom > 0.35) {
            vec3 right2 = normalize(cross(fwd2, vec3(0.0, 1.0, 0.0)));
            vec3 up2    = cross(right2, fwd2);
            vec3 rel    = rd * (dot(C2, fwd2) / denom) - C2;
            vec2 guv    = vec2(dot(rel, right2) / 36.0 + 0.5, 0.5 - dot(rel, up2) / 36.0);
            if (guv.x > 0.01 && guv.x < 0.99 && guv.y > 0.01 && guv.y < 0.99) {
                vec4 gtex = sampleSharpened2D(uGemDetail, guv, zoom, 0.50);
                gemLin  = pow(max(gtex.rgb, vec3(1e-5)), vec3(2.2));
                gemMask = gtex.a * smoothstep(0.49, 0.24, length(guv - 0.5));
            }
        }
    }

    // ------------------------------------------------------------------------
    // CASCADE 2: Tight Sub-Boxes (NGC 3293 NE + Great Carina South)
    // ------------------------------------------------------------------------
    if ((uVisibleMask & 2) != 0 && T > 0.015) {
        vec3 carMin = vec3(-130.0, -105.0, -95.0);
        vec3 carMax = vec3( 160.0,  115.0, 245.0);

        vec3 subMin = (rd.z < 0.0) ? vec3( 28.0,   6.0, -90.0) : vec3(-125.0, -95.0, 118.0);
        vec3 subMax = (rd.z < 0.0) ? vec3( 94.0,  70.0, -26.0) : vec3( 155.0, 115.0, 245.0);
        vec2 hit = intersectAABB(vec3(0.0), rd, subMin, subMax);

        if (hit.y > hit.x) {
            int steps = (rd.z < 0.0)
                ? int(mix(16.0, 26.0, min(zoom, 1.25)))
                : int(mix(24.0, 38.0, min(zoom, 1.25)));
            float ds = (hit.y - hit.x) / float(steps);
            vec3 invCarSpan = 1.0 / (carMax - carMin);
            vec3 C3 = vec3(69.52, -23.82, 147.73);
            float zoomT = smoothstep(0.25, 1.15, zoom);
            vec3 gemEmitBase = (gemMask > 0.002) ? (gemLin * mix(0.020, 0.028, zoomT)) : vec3(0.0);
            vec3 carEmitBase = (carMask > 0.002) ? (pow(max(carLin, vec3(1e-6)), vec3(1.06)) * mix(0.032, 0.046, zoomT)) : vec3(0.0);
            float carPhotoDarkBase = (carMask > 0.002) ? ((1.0 - smoothstep(0.010, 0.12, carLuma)) * smoothstep(0.55, 0.88, carMask) * 0.045) : 0.0;
            for (int i = 0; i < steps; i++) {
                if (T < 0.015) break;
                float t = hit.x + (float(i) + 0.5) * ds;
                vec3 p = rd * t;
                vec3 warp = (textureLod(uVolNoise, p * 0.014, 0.0).rgb - 0.5) * 2.8;
                vec3 uvw = (p + warp - carMin) * invCarSpan;
                if (any(lessThan(uvw, vec3(0.0))) || any(greaterThan(uvw, vec3(1.0)))) continue;
                vec4 vol = textureLod(uVolCarina, uvw, 0.0);
                if (vol.r + vol.g + vol.b + vol.a < 0.008) continue;
                vec3 fil = sampleMarchNoise(p, 0.026);
                float dust  = erodeDensity(vol.r, fil.z, 0.24) * (0.65 + 0.65 * fil.x);
                float hAlph = erodeDensity(vol.g, fil.z, 0.34) * (0.52 + 0.78 * fil.y);
                float oiii  = erodeDensity(vol.b, fil.z, 0.32) * (0.56 + 0.66 * fil.x);
                float ion   = vol.a;
                float gemDamp = mix(1.0, (uHasGemDetail != 0) ? 0.12 : 0.28, smoothstep(20.0, -25.0, p.z));
                float mysClear = ((uHasMysticWide != 0 || uHasMysticDetail != 0) && p.z > 100.0)
                    ? smoothstep(9.0, 26.0, length(p - C3))
                    : 1.0;
                vec3 emit = (vec3(0.84, 0.20, 0.26) * hAlph * 0.016
                           + vec3(0.20, 0.52, 0.86) * oiii * 0.013
                           + vec3(0.98, 0.62, 0.26) * (hAlph * ion * fil.y) * 0.016) * gemDamp * mysClear;
                float sigmaT = (dust * 0.036 + (hAlph + oiii) * 0.004) * mysClear;
                if (gemMask > 0.002 && p.z < -25.0) {
                    float gemDepth = smoothstep(-25.0, -48.0, p.z);
                    emit = mix(emit, gemEmitBase, gemMask * gemDepth * 0.92);
                }
                if (carMask > 0.002 && p.z > 115.0) {
                    float carDepth = smoothstep(115.0, 155.0, p.z);
                    float wCar = carMask * carDepth * 0.95;
                    float volDensity = clamp(hAlph + oiii + dust * 0.75, 0.0, 1.0);
                    emit = mix(emit, carEmitBase * (0.42 + 0.75 * volDensity), wCar);
                    sigmaT = max(sigmaT, carPhotoDarkBase * carDepth);
                }

                float ext = exp(-sigmaT * ds);
                float weight = (sigmaT > 1e-4) ? ((1.0 - ext) / sigmaT) : ds;
                accum += T * emit * weight;
                T *= ext;
            }
        }
    }

    if ((uVisibleMask & 4) != 0 && T > 0.015) {
        renderMysticMountain(rd, zoom, accum, T);
    }
    if ((uVisibleMask & 8) != 0 && T > 0.015) {
        renderEtaCarinaeHomunculus(rd, zoom, accum, T);
    }

    float rawCov = clamp(1.0 - T, 0.0, 1.0);
    float maxE = max(accum.r, max(accum.g, accum.b));
    if (rawCov < 0.001 && maxE < 1e-5) discard;
    float cov = min(rawCov, clamp(maxE * 4.2 + rawCov * 0.38, 0.0, 0.88));
    float alphaEst = clamp(max(cov, maxE * 2.8), 0.001, 1.0);
    vec3 unpre     = accum / alphaEst;
    vec3 disp      = unpre / (1.0 + max(unpre - 0.96, vec3(0.0)) * 0.36);
    vec3 outRgb    = fastToSrgb(disp) * alphaEst * uVolFade;
    fragColor = vec4(outRgb, cov * uVolFade);
}