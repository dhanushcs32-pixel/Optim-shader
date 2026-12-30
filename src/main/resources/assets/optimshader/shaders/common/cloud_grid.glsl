const vec3 CUMULUS_SCALES[4] = vec3[4](
    vec3(290.0, 152.0, 420.0), vec3(220.0, 110.0, 310.0),
    vec3(365.0, 155.0, 460.0), vec3(250.0, 126.0, 340.0)
);
const float CUMULUS_DENS[4] = float[4](0.185, 0.185, 0.175, 0.185);

const vec3 CONGESTUS_SCALES[4] = vec3[4](
    vec3(459.0, 418.0, 567.0), vec3(392.0, 459.0, 513.0),
    vec3(540.0, 392.0, 729.0), vec3(432.0, 473.0, 594.0)
);
const float CONGESTUS_DENS[4] = float[4](0.120, 0.120, 0.115, 0.125);

const vec3 SC_SCALES[4] = vec3[4](
    vec3(1150.0, 244.0, 1010.0), vec3(1190.0, 210.0, 1045.0),
    vec3(1295.0, 226.0,  685.0), vec3(1115.0, 270.0, 1045.0)
);
const float SC_DENS[4] = float[4](0.112, 0.105, 0.108, 0.126);

const vec3 ANVIL_SCALES[4] = vec3[4](
    vec3(3500.0, 1500.0, 3900.0), vec3(3250.0, 1440.0, 4050.0),
    vec3(3650.0, 1580.0, 3750.0), vec3(3400.0, 1520.0, 3850.0)
);

const vec4 VAR_MASKS[4] = vec4[4](
    vec4(1.0, 0.0, 0.0, 0.0), vec4(0.0, 1.0, 0.0, 0.0),
    vec4(0.0, 0.0, 1.0, 0.0), vec4(0.0, 0.0, 0.0, 1.0)
);

vec2 getStormWindDir() {
    float l2 = dot(uWindDir, uWindDir);
    return (l2 > 1e-4) ? (uWindDir * inversesqrt(l2)) : vec2(0.93473, 0.35536);
}

vec3 cumulusHash32(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yxz + 33.33);
    return fract((p3.xxy + p3.yzz) * p3.zyx);
}

float evalOrganicRainFront(vec2 worldXZ, vec2 camXZ) {
    float warp = (textureLod(uCloudWeatherMap, (worldXZ - uCloudWind.xz * 0.35) * 0.00014, 0.0).a - 0.5) * 3200.0;
    float distBehind = (uFrontLead + warp) - dot(worldXZ - camXZ, getStormWindDir());
    float spatial = smoothstep(-900.0, 2400.0, distBehind) * uFrontStrength;
    return clamp(max(spatial, uRainMorph), 0.0, 1.0);
}