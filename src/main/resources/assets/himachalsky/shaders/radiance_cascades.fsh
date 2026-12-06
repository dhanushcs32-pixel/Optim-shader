#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uOpaqueColorTex;
uniform sampler2D uOpaqueDepthTex;
uniform sampler2D uPrevGiTex;
uniform sampler2D uWorldHeightmap;

uniform mat4 uProj;
uniform mat4 uInvProj;
uniform mat4 uInvViewMat;
uniform mat4 uPrevViewProj;

uniform vec3 uCamPos;
uniform vec3 uPrevCamPos;
uniform vec3 uSunDir;
uniform vec3 uSkyZenith;
uniform vec3 uSkyHorizon;
uniform float uSunsetFactor;
uniform float uDuskFactor;
uniform vec2 uDepthLin;
uniform float uNightFactor;
uniform float uStormDarken;

uniform vec2 uHeightCenterXZ;
uniform float uHeightSpan;
uniform vec2 uFullInvRes;
uniform int uFrameIndex;
uniform int uHasPrevFrame;

const float PI = 3.14159265;
const float TWO_PI = 6.28318530;

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

float linearDist(float d) {
    return 1.0 / max(d * uDepthLin.x + uDepthLin.y, 1e-6);
}

vec3 reconstructViewPos(vec2 uv, float depth) {
    vec4 clip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 v = uInvProj * clip;
    return v.xyz / v.w;
}

float fetchDepth(ivec2 pix, ivec2 maxPix) {
    return texelFetch(uOpaqueDepthTex, clamp(pix, ivec2(0), maxPix), 0).r;
}

// Build orthonormal tangent basis around world/view normal
void buildBasis(vec3 n, out vec3 t, out vec3 b) {
    vec3 up = (abs(n.y) < 0.92) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    t = normalize(cross(up, n));
    b = cross(n, t);
}

void main() {
    ivec2 fullSize = textureSize(uOpaqueDepthTex, 0);
    ivec2 maxPix   = fullSize - ivec2(1);
    ivec2 fullPix  = clamp(ivec2(vUv * vec2(fullSize)), ivec2(0), maxPix);
    vec2  exactUv  = (vec2(fullPix) + 0.5) * uFullInvRes;

    float depth = texelFetch(uOpaqueDepthTex, fullPix, 0).r;
    if (depth >= 0.9999) {
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    vec3 vPos = reconstructViewPos(exactUv, depth);
    float viewDist = -vPos.z;
    float depthPack = sqrt(clamp(viewDist / 256.0, 0.0, 1.0));
    if (viewDist > 110.0) {
        fragColor = vec4(0.0, 0.0, 0.0, depthPack);
        return;
    }

    // Exact texelFetch normal reconstruction (zero Moire striping)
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
    if (dot(vNorm, -vPos) < 0.0) vNorm = -vNorm;
    vec3 wNorm = normalize(mat3(uInvViewMat) * vNorm);

    vec3 worldPos = uCamPos + (uInvViewMat * vec4(vPos, 1.0)).xyz;

    // Check outdoor sky-exposure (prevents leaking outdoor sky fill into caves/interiors)
    vec2 hmRel = (worldPos.xz - uHeightCenterXZ) / uHeightSpan;
    float outdoorMask = 1.0;
    if (abs(hmRel.x) < 0.48 && abs(hmRel.y) < 0.48) {
        float surfY = texture(uWorldHeightmap, hmRel + 0.5).r;
        if (surfY > -500.0) {
            outdoorMask = smoothstep(surfY - 3.8, surfY - 0.8, worldPos.y);
        }
    }

    // Temporal golden-ratio rotation across 16 frames (~64 effective rays after accumulation)
    float phiBase = ignHash(gl_FragCoord.xy + vec2(float(uFrameIndex & 15) * 19.37, float((uFrameIndex >> 2) & 15) * 11.73)) * TWO_PI;
    vec3 vT, vB;
    buildBasis(vNorm, vT, vB);

    // Sky hemisphere fill color for escaped rays (cool alpine zenith in day, rose-amber at sunset, dark indigo at night)
    // True live Sky-Dome Radiance (Golden Amber at sunset, Vivid Rose-Magenta/Violet at dusk, Azure at midday)
    vec3 baseSkyLin = pow(max(mix(uSkyHorizon, uSkyZenith, 0.42), vec3(0.0)), vec3(2.2));
    vec3 goldenSky  = vec3(0.72, 0.32, 0.14);
    vec3 duskSky    = vec3(0.68, 0.22, 0.56);
    vec3 skyFill    = mix(baseSkyLin, goldenSky, uSunsetFactor * 0.72);
    skyFill         = mix(skyFill, duskSky, uDuskFactor * 0.88);
    skyFill        *= mix(1.0, 0.35, uStormDarken) * mix(1.0, 0.04, uNightFactor) * outdoorMask;

    // 2-Scale Radiance Cascades: 4 azimuth rays x 4 exponential steps (0.65m .. 14m)
    vec2 fullSizeF = vec2(fullSize);
    vec3 giAccum = vec3(0.0);
    float rayBias = 0.08 + viewDist * 0.008;
    vec3 origin = vPos + vNorm * rayBias;

    for (int r = 0; r < 4; ++r) {
        float az = phiBase + float(r) * (TWO_PI * 0.25);
        // Cosine-weighted elevation alternates low grazing bounce & upper hemisphere bounce
        float elevCos = ((r & 1) == 0) ? 0.58 : 0.84;
        float elevSin = sqrt(max(0.0, 1.0 - elevCos * elevCos));
        vec3 rayDir = normalize(vT * (cos(az) * elevSin) + vB * (sin(az) * elevSin) + vNorm * elevCos);

        bool hit = false;
        vec3 rayRad = vec3(0.0);

        for (int s = 0; s < 4; ++s) {
            // Cascade 0 (0.65m, 1.7m) -> Cascade 1 (4.2m, 10.5m)
            float stepT = (s == 0) ? 0.65 : (s == 1 ? 1.75 : (s == 2 ? 4.4 : 10.8));
            stepT *= (0.78 + 0.44 * fract(phiBase * 0.3183 + float(r) * 0.27 + float(s) * 0.19));
            vec3 p = origin + rayDir * stepT;
            if (p.z >= -0.10) break;

            vec4 clip = uProj * vec4(p, 1.0);
            vec2 suv = (clip.xy / clip.w) * 0.5 + 0.5;
            if (any(lessThan(suv, vec2(0.004))) || any(greaterThan(suv, vec2(0.996)))) break;

            ivec2 spix = clamp(ivec2(suv * fullSizeF), ivec2(0), maxPix);
            float sceneD = texelFetch(uOpaqueDepthTex, spix, 0).r;
            if (sceneD >= 0.9999) continue;

            float rayLin = -p.z;
            float sceneLin = linearDist(sceneD);
            float delta = rayLin - sceneLin;
            float maxThick = 0.45 + stepT * 0.24;

            if (delta > 0.05 && delta < maxThick) {
                vec3 hitSrgb = texelFetch(uOpaqueColorTex, spix, 0).rgb;
                vec3 hitLin = pow(max(hitSrgb, vec3(0.0)), vec3(2.2));
                // Boost warm/saturated bounce & glowing emissive blocks (torches, lava, campfires)
                float luma = dot(hitLin, vec3(0.2126, 0.7152, 0.0722));
                float maxC = max(hitLin.r, max(hitLin.g, hitLin.b));
                float minC = min(hitLin.r, min(hitLin.g, hitLin.b));
                float sat = (maxC - minC) / max(maxC, 1e-4);
                // Only boost genuinely glowing/warm emissive blocks (torches/lava/lanterns), never grey/white bark
                float emissiveBoost = 1.0 + smoothstep(0.68, 0.96, luma) * smoothstep(0.22, 0.55, sat) * 1.65;
                float atten = 1.0 / (1.0 + stepT * 0.16);
                rayRad = hitLin * emissiveBoost * atten;
                hit = true;
                break;
            }
        }

        if (!hit) {
            vec3 wRay = normalize(mat3(uInvViewMat) * rayDir);
            float skyVis = smoothstep(-0.15, 0.35, wRay.y);
            rayRad = skyFill * (0.45 + 0.55 * skyVis);
        }
        giAccum += rayRad;
    }

    vec3 currGI = (giAccum * 0.25) * smoothstep(110.0, 62.0, viewDist);

    // Temporal Reprojection against previous frame's Radiance Cascade buffer
    vec3 finalGI = currGI;
    if (uHasPrevFrame != 0) {
        vec4 prevClip = uPrevViewProj * vec4(worldPos - uPrevCamPos, 1.0);
        if (prevClip.w > 0.05) {
            vec2 prevUv = (prevClip.xy / prevClip.w) * 0.5 + 0.5;
            if (all(greaterThan(prevUv, vec2(0.004))) && all(lessThan(prevUv, vec2(0.996)))) {
                vec4 prevSample = texture(uPrevGiTex, prevUv);
                float prevDist = prevSample.a * prevSample.a * 256.0;
                float prevRayDist = length(worldPos - uPrevCamPos);
                float relErr = abs(prevDist - prevRayDist) / max(prevRayDist, 1.0);
                if (relErr < 0.08 && prevSample.a < 0.995) {
                    // 88% temporal history converges 4 rays/frame into silky ~32-ray GI
                    finalGI = mix(prevSample.rgb, currGI, 0.13);
                }
            }
        }
    }

    fragColor = vec4(clamp(finalGI, vec3(0.0), vec3(2.5)), depthPack);
}
