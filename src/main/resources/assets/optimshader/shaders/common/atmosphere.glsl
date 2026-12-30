const vec3 SIGMA_ABS = vec3(0.30, 0.092, 0.058);

float sampleCloudShadow(vec3 worldPos, vec3 sunDir) {
    if (sunDir.y <= 0.01) return 1.0;
    float aboveFade = 1.0 - smoothstep(uShadowRefY + 25.0, uShadowRefY + 180.0, worldPos.y);
    if (aboveFade <= 0.005) return 1.0;
    float tToRef = max(0.0, uShadowRefY - worldPos.y) / max(sunDir.y, 0.14);
    vec2 projXZ = worldPos.xz + sunDir.xz * tToRef;
    vec2 rel = (projXZ - uShadowCenterXZ) / uShadowSpan;
    float edgeFade = 1.0 - smoothstep(0.41, 0.49, max(abs(rel.x), abs(rel.y)));
    if (edgeFade <= 0.005) return 1.0;
    float rawSh = clamp(textureLod(uCloudShadowMap, rel + 0.5, 0.0).r, 0.0, 1.0);
    return mix(1.0, rawSh, edgeFade * aboveFade);
}

vec3 evalSkyReflectionLinear(vec3 reflDir, vec3 worldPos) {
    vec3 rd = normalize(vec3(reflDir.x, max(reflDir.y, 0.005), reflDir.z));
    vec3 sun = uSunDir;
    float elev = clamp(rd.y, 0.0, 1.0);
    vec2 rdH = normalize(rd.xz + vec2(1e-5));
    vec2 sunH = normalize(sun.xz + vec2(1e-5));
    float sunAz = dot(rdH, sunH);
    float sunHorizAlign = max(sunAz, 0.0);
    float azWrap = clamp(0.5 + 0.5 * sunAz, 0.0, 1.0);

    float pinkDirMask = clamp(uDuskFactor * (1.0 - uNightFactor * 0.90), 0.0, 1.0);
    vec3 baseHoriz = uSkyHorizon;
    vec3 effMid    = uSkyMid;
    vec3 effZen    = uSkyZenith;
    float warmGlow = (sunHorizAlign > 0.002)
        ? (pow(sunHorizAlign, mix(2.4, 1.25, uSunsetFactor)) * exp(-elev * mix(5.0, 2.4, uSunsetFactor)))
        : 0.0;
    if (pinkDirMask > 0.005) {
        float azSafe = max(azWrap, 1e-5);
        float solarSide = pow(azSafe, 1.15);
        float midSolar  = pow(azSafe, 1.35);
        float zenSolar  = pow(azSafe, 1.65) * 0.55;
        float sb0 = 4.0 * azWrap * (1.0 - azWrap);
        float sb2 = (sb0 * sb0) * (0.57 + 0.43 * sb0);
        vec3 antiHoriz = vec3(0.18, 0.25, 0.44) * mix(1.0, 0.44, uTwilightDark);
        vec3 sideLilac = vec3(0.42, 0.34, 0.52) * mix(1.0, 0.52, uTwilightDark);
        vec3 antiMid   = vec3(0.12, 0.18, 0.38) * mix(1.0, 0.44, uTwilightDark);
        vec3 midLilac  = vec3(0.32, 0.28, 0.48) * mix(1.0, 0.50, uTwilightDark);
        vec3 antiZen   = vec3(0.065, 0.10, 0.28) * mix(1.0, 0.40, uTwilightDark);
        baseHoriz = mix(antiHoriz, uSkyHorizon, mix(1.0, solarSide, pinkDirMask));
        baseHoriz = mix(baseHoriz, sideLilac, sb2 * pinkDirMask * 0.34);
        effMid    = mix(antiMid, uSkyMid, mix(1.0, midSolar, pinkDirMask));
        effMid    = mix(effMid, midLilac, sb2 * pinkDirMask * 0.30);
        effZen    = mix(antiZen, uSkyZenith, mix(1.0, zenSolar, pinkDirMask));
        float warmPink = pow(azSafe, 2.1) * exp(-elev * 2.8);
        warmGlow = mix(warmGlow, warmPink, pinkDirMask);
    }
    if (uSunsetFactor > 0.01 && uNightFactor < 0.99) {
        float invAz = max(1.0 - azWrap, 0.0);
        float sunsetAnti = invAz * sqrt(invAz) * uSunsetFactor * (1.0 - pinkDirMask * 0.60) * (1.0 - uNightFactor);
        baseHoriz = mix(baseHoriz, vec3(0.46, 0.44, 0.60), sunsetAnti * 0.58);
        effMid    = mix(effMid, vec3(0.26, 0.35, 0.58), sunsetAnti * 0.68);
        effZen    = mix(effZen, vec3(0.14, 0.22, 0.46), sunsetAnti * 0.45);
    }
    vec3 horizCol = mix(baseHoriz, uSkyHorizonWarm, clamp(warmGlow * (0.45 + 0.55 * uSunsetFactor) + uSunsetFactor * 0.22 * azWrap, 0.0, 1.0));
    vec3 skyCol = mix(horizCol, effMid, smoothstep(0.0, 0.38, elev));
    skyCol = mix(skyCol, effZen, smoothstep(0.22, 0.86, elev));

    float stormAmt = max(uStormDarken, uRainMorph);
    float rClr = (1.0 - smoothstep(0.05, 0.72, stormAmt)) * (1.0 - uStratusMist * 0.84);
    if (uSunsetFactor > 0.01 && rClr > 0.02) {
        float solarRibbon = pow(max(sunHorizAlign, 1e-5), 2.2) * exp(-abs(rd.y - 0.02) * 8.5);
        float mArg = (elev - 0.22) / 0.15;
        float magentaArch = pow(max(sunHorizAlign, 1e-5), 1.1) * exp(-(mArg * mArg));
        skyCol += vec3(0.95, 0.36, 0.08) * solarRibbon * uSunsetFactor * 0.24 * rClr;
        skyCol += vec3(0.45, 0.15, 0.32) * magentaArch * uSunsetFactor * 0.14 * rClr;
    }
    if (uDuskFactor > 0.01 && rClr > 0.02) {
        skyCol += vec3(0.62, 0.34, 0.42) * exp(-abs(rd.y - 0.11) * 5.2) * (azWrap * azWrap) * uDuskFactor * 0.15 * rClr * (1.0 - uTwilightDark * 0.45);
    }
    float twilightBand = smoothstep(-0.22, -0.02, sun.y) * (1.0 - smoothstep(-0.02, 0.10, sun.y));
    if (twilightBand > 0.005 && rClr > 0.02) {
        skyCol += vec3(0.46, 0.22, 0.16) * twilightBand * exp(-abs(rd.y) * 9.0) * 0.16 * rClr * (1.0 - uDuskFactor * 0.75) * (0.22 + 0.78 * azWrap);
    }

    if (uStratusMist > 0.01) {
        float stTwi = 1.0 - 0.28 * uTwilightDark * (1.0 - uNightFactor * 0.70);
        vec3 mistSky = vec3(0.64, 0.69, 0.75) * (1.0 - uNightFactor * 0.88) * stTwi;
        skyCol = mix(skyCol, mistSky, uStratusMist * 0.65);
    }
    if (stormAmt > 0.01) {
        float warmTint = max(uSunsetFactor, uDuskFactor) * (1.0 - uNightFactor * 0.90);
        vec3 stormSky = (vec3(0.28, 0.32, 0.40) + vec3(0.055 * warmTint, 0.008 * warmTint, 0.020 * uDuskFactor * (1.0 - uNightFactor * 0.90)))
                      * (1.0 - uNightFactor * 0.88);
        skyCol = mix(skyCol, stormSky, smoothstep(0.0, 0.78, stormAmt));
    }
    if (uLightningFlash > 0.005) {
        skyCol += vec3(0.45, 0.56, 0.78) * uLightningFlash * (0.32 + 0.48 * smoothstep(0.0, 0.45, elev));
    }

    float sunDot = max(dot(rd, sun), 0.0);
    float sd2 = sunDot * sunDot;
    float sd4 = sd2 * sd2;
    float sd8 = sd4 * sd4;
    float sd16 = sd8 * sd8;
    float sd32 = sd16 * sd16;
    float sd64 = sd32 * sd32;
    float sunAbove = smoothstep(-0.10, 0.03, sun.y) * (1.0 - stormAmt * 0.86) * (1.0 - uStratusMist * 0.65);
    float mieRefl = (sd8 * sunDot) * (0.05 + 0.20 * uSunsetFactor) + sd64 * (0.06 + 0.28 * uSunsetFactor);
    skyCol += uSunColor * mieRefl * sunAbove * (1.0 - uNightFactor * 0.94);
    vec3 moonDirR = -sun;
    float moonAboveR = smoothstep(-0.04, 0.08, moonDirR.y) * smoothstep(0.0, 0.025, rd.y) * (1.0 - stormAmt * 0.90) * (1.0 - uStratusMist * 0.72);
    float moonDotR = max(dot(rd, moonDirR), 0.0);
    float moonNightR = smoothstep(0.05, 0.65, max(uNightFactor, uTwilightDark * 0.45));
    if (moonAboveR > 0.005 && moonDotR > 0.70 && moonNightR > 0.005) {
        float mr2 = moonDotR * moonDotR;
        float mr4 = mr2 * mr2;
        float mr8 = mr4 * mr4;
        float mr16 = mr8 * mr8;
        float mCoronaR = (mr16 * mr16 * mr16) * 0.14;
        float mDiscR = smoothstep(0.99935, 0.99962, moonDotR) * 0.52;
        skyCol += (vec3(0.42, 0.56, 0.82) * mCoronaR + vec3(0.86, 0.91, 0.98) * mDiscR) * moonAboveR * moonNightR;
    }

    if (uTwilightDark > 0.01) {
        float upperMask = mix(0.28, 1.0, smoothstep(0.04, 0.52, elev));
        skyCol *= mix(1.0, 0.80, uTwilightDark * (1.0 - uNightFactor * 0.85) * upperMask);
    }

    if (stormAmt < 0.72 && uStratusMist < 0.50 && rd.y > 0.03) {
        float tCloud = 580.0 / max(rd.y, 0.08);
        vec2 cXZ = worldPos.xz + uCloudSeed.xy + rd.xz * min(tCloud, 9500.0);
        float cMid = texture(uMidClouds2D, (cXZ - uCloudWind.xz * 0.8) / 3200.0).r;
        float cHigh = texture(uHighClouds2D, (cXZ - uCloudWind.xz * 1.4) / 6200.0).b;
        float cloudCov = clamp(cMid * 0.45 + cHigh * 0.32, 0.0, 0.78) * smoothstep(0.03, 0.22, rd.y);
        vec3 cloudCol = mix(vec3(0.92, 0.95, 0.99), vec3(1.0, 0.62, 0.38), uSunsetFactor * rClr);
        cloudCol = mix(cloudCol, vec3(0.24, 0.28, 0.36), smoothstep(0.0, 0.78, stormAmt) * 0.92);
        cloudCol *= mix(1.0, 0.14, max(uNightFactor, uTwilightDark * 0.72));
        skyCol = mix(skyCol, cloudCol, cloudCov * 0.68);
    }

    vec3 skyLin = pow(max(skyCol, vec3(1e-6)), vec3(2.2));
    return acesFilm(skyLin * mix(0.94, 1.04, uNightFactor));
}

vec3 applyAtmosphericHaze(vec3 colLin, vec3 wPos, vec3 viewWorldDir, float viewDist, float outdoorMask) {
    if (uHazeParams0.w <= 0.005 || outdoorMask <= 0.01 || viewDist <= 10.0) return colLin;
    float distRamp = smoothstep(12.0, 44.0, viewDist);
    float kd = uHazeParams0.x * (wPos.y - uCamPos.y);
    float heightInt = (abs(kd) < 0.30)
        ? (1.0 + kd * (-0.5 + kd * (0.1666667 - 0.0416667 * kd)))
        : ((1.0 - exp(-kd)) / kd);
    float valleyOpt = max(0.0, uHazeParams0.y * viewDist * heightInt);
    float valleyFog = clamp((1.0 - exp(-valleyOpt)) * distRamp, 0.0, uHazeParams0.z);
    float mieFog = 0.0;
    if (uHazeParams1.z > 0.005) {
        float sunCos = max(dot(viewWorldDir, uSunDir), 0.0);
        float miePhase = (sunCos > 0.002) ? pow(sunCos, uHazeParams1.x) : 0.0;
        float lookDownAtten = smoothstep(-0.78, -0.04, viewWorldDir.y);
        float mieDist = (1.0 - exp(-viewDist * uHazeParams1.y)) * distRamp;
        mieFog = clamp(mieDist * (0.09 + 0.46 * miePhase) * uHazeParams1.z * (0.28 + 0.72 * lookDownAtten), 0.0, uHazeParams1.w * 0.76);
    }
    vec3 dirValley = uHazeValleyLin;
    float dirMask = clamp(uDuskFactor * (1.0 - uNightFactor * 0.90), 0.0, 1.0);
    if (dirMask > 0.005) {
        float hazeSolar = pow(clamp(0.5 + 0.5 * dot(normalize(viewWorldDir.xz + vec2(1e-5)), normalize(uSunDir.xz + vec2(1e-5))), 1e-5, 1.0), 1.25);
        vec3 coolValley = mix(vec3(0.14, 0.26, 0.48), vec3(0.032, 0.048, 0.12), uDuskFactor / max(uSunsetFactor + uDuskFactor, 1e-4)) * mix(1.0, 0.36, uTwilightDark);
        dirValley = mix(coolValley, uHazeValleyLin, mix(1.0, hazeSolar, dirMask));
    }
    float totalFog = clamp(1.0 - (1.0 - valleyFog) * (1.0 - mieFog), 0.0, 0.54) * outdoorMask;
    vec3 fogCol = (mieFog > 0.0005) ? mix(dirValley, uHazeMieLin, clamp(mieFog / max(valleyFog + mieFog, 1e-4), 0.0, 1.0)) : dirValley;
    return mix(colLin, fogCol, totalFog);
}