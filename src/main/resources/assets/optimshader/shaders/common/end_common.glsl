vec4 sampleSharpened2D(sampler2D tex, vec2 uv, float zoom, float strength) {
    vec4 c = texture(tex, uv);
    float amt = smoothstep(0.20, 1.15, zoom) * strength;
    if (amt <= 0.001) return c;
    vec2 ts = 1.0 / max(vec2(textureSize(tex, 0)), vec2(1.0));
    vec3 l = texture(tex, uv + vec2(-ts.x, 0.0)).rgb;
    vec3 r = texture(tex, uv + vec2( ts.x, 0.0)).rgb;
    vec3 u = texture(tex, uv + vec2(0.0, -ts.y)).rgb;
    vec3 d = texture(tex, uv + vec2(0.0,  ts.y)).rgb;
    vec3 mn = min(c.rgb, min(min(l, r), min(u, d)));
    vec3 mx = max(c.rgb, max(max(l, r), max(u, d)));
    vec3 avg = (l + r + u + d) * 0.25;
    vec3 sharp = clamp(c.rgb + (c.rgb - avg) * (amt * 1.45), mn * 0.90, min(vec3(1.0), mx * 1.10));
    return vec4(sharp, c.a);
}