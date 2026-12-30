const float PI = 3.14159265;

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float ignHash(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
}

vec3 fastToLinear(vec3 c) {
    vec3 x = clamp(c, vec3(0.0), vec3(1.0));
    return (x * x) * (0.646 + x * (0.528 - 0.174 * x));
}

vec3 fastToSrgb(vec3 c) {
    vec3 u = sqrt(clamp(c, vec3(0.0), vec3(1.0)));
    return u * (1.295 + u * (-0.780 + u * (0.785 - 0.300 * u)));
}

float fastAtan(float x) {
    float ax = abs(x);
    bool inv = (ax > 1.0);
    float u = inv ? (1.0 / ax) : ax;
    float r = u * (1.030098 - u * (0.178400 + 0.066300 * u));
    if (inv) r = 1.57079632 - r;
    return (x < 0.0) ? -r : r;
}

vec3 acesFilm(vec3 x) {
    const float a = 2.51, b = 0.03, c = 2.43, d = 0.59, e = 0.14;
    vec3 aces = clamp((x * (a * x + b)) / (x * (c * x + d) + e), 0.0, 1.0);
    vec3 over = max(aces - vec3(0.74), vec3(0.0)) / 0.26;
    vec3 knee = vec3(0.74) + 0.215 * (over / (vec3(1.0) + 0.85 * over));
    return mix(aces, knee, step(vec3(0.74), aces));
}