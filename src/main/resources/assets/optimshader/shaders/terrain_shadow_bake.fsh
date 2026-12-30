#version 330 core

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uWorldHeightmap;
uniform vec3 uSunDir;
uniform ivec2 uOriginTexel;
uniform float uMaxHeightY;
uniform float uWaterDepthMargin;

void main() {
    vec3 sun = normalize(uSunDir);
    if (sun.y <= 0.015) {
        if (-sun.y > 0.04) {
            sun = -sun;
        } else {
            fragColor = vec4(-1000.0, 1.0, -1000.0, 1.0);
            return;
        }
    }

    ivec2 sz = textureSize(uWorldHeightmap, 0);
    ivec2 pix = clamp(ivec2(gl_FragCoord.xy), ivec2(0), sz - ivec2(1));
    ivec2 relPix = (pix - uOriginTexel + sz) % sz;

    vec4 selfHm = texelFetch(uWorldHeightmap, pix, 0);
    float selfSolid = selfHm.r;
    if (selfSolid <= -500.0) {
        float nbRef = -1000.0;
        const ivec2 offs[4] = ivec2[4](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1));
        float bestNb = -1000.0;
        for (int i = 0; i < 4; ++i) {
            ivec2 nr = relPix + offs[i];
            if (nr.x >= 0 && nr.x < sz.x && nr.y >= 0 && nr.y < sz.y) {
                float v = texelFetch(uWorldHeightmap, (nr + uOriginTexel) % sz, 0).r;
                if (v > bestNb) bestNb = v;
            }
        }
        if (bestNb > -500.0) nbRef = bestNb - 3.0;
        fragColor = vec4(nbRef, 1.0, nbRef, 1.0);
        return;
    }

    float bestSolidH = -1000.0;
    float bestSolidT = 1.0;
    float bestCanH = -1000.0;
    float bestCanT = 2.0;

    if (selfHm.b > selfSolid + 0.5) {
        bestCanH = selfHm.b - 1.35;
        bestCanT = 2.0;
    }

    float horizLen = length(sun.xz);
    if (horizLen > 0.01) {
        vec2 dirXZ = sun.xz / horizLen;
        float tanElev = sun.y / horizLen;
        vec2 startP = vec2(relPix) + 0.5;

        float refMinY = (selfHm.a > 1.5) ? (selfSolid - uWaterDepthMargin) : selfSolid;
        float t = 1.0;
        for (int i = 0; i < 72; ++i) {
            float dropY = t * tanElev;
            if (refMinY + dropY > uMaxHeightY) break;

            ivec2 nbRel = ivec2(floor(startP + dirXZ * t));
            if (nbRel.x < 0 || nbRel.x >= sz.x || nbRel.y < 0 || nbRel.y >= sz.y) break;

            if (nbRel != relPix) {
                ivec2 nbPix = (nbRel + uOriginTexel) % sz;
                vec4 nb = texelFetch(uWorldHeightmap, nbPix, 0);
                if (nb.r > -500.0) {
                    float hSolid = nb.r - dropY;
                    if (hSolid > bestSolidH) {
                        bestSolidH = hSolid;
                        bestSolidT = t;
                    }
                    if (nb.b > nb.r + 0.5) {
                        float hCanTop = nb.b - dropY;
                        float hCanBot = max(nb.r - 0.5, nb.b - 5.5) - dropY;
                        if (hCanTop > bestCanH && hCanBot <= selfSolid + 1.8) {
                            bestCanH = hCanTop;
                            bestCanT = t;
                        }
                    }
                }
            }
            t += (i < 48) ? 1.0 : 2.0;
        }
    }

    if (bestSolidH <= -500.0) { bestSolidH = selfSolid - 3.0; bestSolidT = 1.0; }
    if (bestCanH   <= -500.0) { bestCanH   = selfSolid - 3.0; bestCanT   = 1.0; }
    fragColor = vec4(bestSolidH, bestSolidT, bestCanH, bestCanT);
}