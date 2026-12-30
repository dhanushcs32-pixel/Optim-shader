#version 330 core

uniform mat4 uProjMat;
uniform mat4 uViewMat;
uniform float uViewportW;
uniform float uViewportH;
uniform float uZoomFactor;
uniform int uHasCliffsWide;
uniform float uCliffsFade;
uniform int uFirstStar;

uniform sampler2D uCliffsWide;
uniform samplerBuffer uStarDirBuf;
uniform samplerBuffer uStarColBuf;

out vec2 vLocalPx;
out vec3 vColor;
out vec3 vPsfParams;
out float vStarGain;
out float vSpike;
out float vQuadRadPx;

const vec2 CORNERS[6] = vec2[6](
    vec2(-1.0, -1.0), vec2( 1.0, -1.0), vec2( 1.0,  1.0),
    vec2(-1.0, -1.0), vec2( 1.0,  1.0), vec2(-1.0,  1.0)
);

void main() {
    int starIdx = uFirstStar + gl_InstanceID;
    vec4 dirMag = texelFetch(uStarDirBuf, starIdx);
    vec4 colSpk = texelFetch(uStarColBuf, starIdx);
    vec3 aDir = dirMag.xyz;
    float mag = dirMag.w;
    vec3 aColor = colSpk.rgb;
    float spike = step(0.5, colSpk.a);
    vec2 aCorner = CORNERS[gl_VertexID];

    float minMagVis = mix(0.18, 0.025, clamp(uZoomFactor, 0.0, 1.35));
    float lodVis = smoothstep(minMagVis, minMagVis + 0.075, mag);
    if (spike < 0.5 && lodVis <= 0.002) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        vLocalPx = vec2(0.0); vColor = vec3(0.0); vPsfParams = vec3(1.0); vStarGain = 0.0; vSpike = 0.0; vQuadRadPx = 1.0;
        return;
    }

    vec3 vDir = mat3(uViewMat) * aDir;
    vec4 clip = uProjMat * vec4(vDir, 0.0);
    if (clip.w <= 0.001) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        vLocalPx = vec2(0.0); vColor = vec3(0.0); vPsfParams = vec3(1.0); vStarGain = 0.0; vSpike = 0.0; vQuadRadPx = 1.0;
        return;
    }
    vec2 ndc = clip.xy / clip.w;
    if (abs(ndc.x) > 1.06 || abs(ndc.y) > 1.06) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        vLocalPx = vec2(0.0); vColor = vec3(0.0); vPsfParams = vec3(1.0); vStarGain = 0.0; vSpike = 0.0; vQuadRadPx = 1.0;
        return;
    }

    float cliffTrans = 1.0;
    if (uHasCliffsWide != 0 && aDir.z < -0.15) {
        vec3 pPlane = aDir * (-14.82 / aDir.z);
        vec2 wuv = vec2((pPlane.x / 38.0) + 0.5, 0.5 - ((pPlane.y - 2.35) / 22.0));
        if (wuv.x > 0.005 && wuv.x < 0.995 && wuv.y > 0.005 && wuv.y < 0.995) {
            vec4 wt = textureLod(uCliffsWide, wuv, mix(2.2, 0.8, clamp(uZoomFactor, 0.0, 1.0)));
            if (wt.a > 0.005) {
                vec3 cliffsLin = wt.rgb * wt.rgb;
                float sA0 = smoothstep(0.02, 0.94, wt.a);
                float softA = (sA0 > 1e-5) ? pow(sA0, 1.38) : 0.0;
                float isBlueGas   = smoothstep(0.0, 0.045, cliffsLin.b - max(cliffsLin.r, cliffsLin.g) * 1.02)
                                  * smoothstep(1.6, 3.6, pPlane.y);
                float isUpperVoid = smoothstep(3.0, 5.6, pPlane.y)
                                  * (1.0 - smoothstep(0.004, 0.065, cliffsLin.r));
                float translucent = clamp(max(isBlueGas * 0.76, isUpperVoid * 0.86), 0.0, 0.88);
                float opacity     = clamp(softA * mix(0.98, 0.14, translucent), 0.0, 0.98);
                cliffTrans = 1.0 - opacity * clamp(uCliffsFade, 0.0, 1.0);
                if (cliffTrans < 0.35) {
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    vLocalPx = vec2(0.0); vColor = vec3(0.0); vPsfParams = vec3(1.0); vStarGain = 0.0; vSpike = 0.0; vQuadRadPx = 1.0;
                    return;
                }
            }
        }
    }

    float pxRad = (spike > 0.5)
        ? mix(13.0, 23.0, mag)
        : mix(1.30, 2.50, mag * mag);
    vec2 vp = max(vec2(uViewportW, uViewportH), vec2(1.0));
    vec2 offsetNdc = aCorner * (pxRad * 2.0 / vp);
    gl_Position = vec4(ndc + offsetNdc, 0.999998, 1.0);

    vLocalPx   = aCorner * pxRad;
    vSpike     = spike;
    vQuadRadPx = pxRad;

    if (spike > 0.5) {
        float sig = mix(0.68, 1.02, mag);
        vColor     = aColor;
        vPsfParams = vec3(0.5 / (sig * sig), 1.0 / (sig * 2.2), 1.0 / max(pxRad * 0.28, 1.0));
        vStarGain  = cliffTrans;
    } else {
        float zoomBoost = mix(1.0, 1.85, smoothstep(0.15, 1.25, uZoomFactor));
        float lum = pow(max(mag, 1e-5), 3.6);
        float sig = mix(0.38, 0.64, mag * mag);
        vColor     = mix(aColor, vec3(1.0), lum * 0.35);
        vPsfParams = vec3(0.5 / (sig * sig), 0.0, 0.0);
        vStarGain  = mix(0.008, 1.15, lum) * zoomBoost * lodVis * cliffTrans;
    }
}