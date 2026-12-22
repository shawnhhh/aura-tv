#version 300 es
precision highp float;
precision highp int;
uniform vec4 segments[168];
uniform mat3 nonlinear;
uniform vec3 offset;
uniform mat3 linear;
uniform float peak;
out vec4 pixel;

float reshape(int channel, vec3 s) {
    float v = s[channel];
    int i = 56 * channel;
    for (int k = 0; k < 7; ++k) {
        if (v < segments[i].x) break;
        i += 7;
    }
    vec3 poly = segments[i].yzw;
    float result = poly.x + v * (poly.y + poly.z * v);
    vec4 crossTerms = vec4(s.x * s.y, s.x * s.z, s.y * s.z, s.x * s.y * s.z);
    vec3 singlePower = s;
    vec4 crossPower = crossTerms;
    for (int k = 1; k <= 5; k += 2) {
        result += dot(singlePower, segments[i + k].xyz) + dot(crossPower, segments[i + k + 1]);
        singlePower *= s;
        crossPower *= crossTerms;
    }
    return clamp(result, 0.0, 1.0);
}

// SMPTE ST 2084, expressed in cd/m^2.
vec3 light(vec3 pq) {
    vec3 q = pow(clamp(pq, 0.0, 1.0), vec3(32.0 / 2523.0));
    vec3 ratio = max(q - 3424.0 / 4096.0, 0.0) / (2413.0 / 128.0 - q * (2392.0 / 128.0));
    return 10000.0 * pow(ratio, vec3(16384.0 / 2610.0));
}

void main() {
    // A flattened 65 x 33 x 33 LUT. Use denser chroma sampling around neutral.
    ivec2 pos = ivec2(gl_FragCoord.xy);
    vec2 c = vec2(pos.x % 33, pos.x / 33) / 16.0 - 1.0;
    vec3 code = vec3(float(pos.y) / 64.0, 0.5 + 0.5 * c * abs(c)) * (1023.0 / 1024.0);
    vec3 ipt = vec3(reshape(0, code), reshape(1, code), reshape(2, code));
    vec3 lms = linear * light(nonlinear * (ipt - offset));
    // HPE LMS -> BT.2020 -> BT.709, column major.
    vec3 wide = mat3(3.06439677, -0.65613131, 0.01736063,
                     -2.16596123, 1.78556941, -0.04724453,
                     0.10155741, -0.12943951, 1.02988947) * lms;
    vec3 rgb = mat3(1.660491, -0.124550, -0.018151,
                    -0.587641, 1.132900, -0.100579,
                    -0.072850, -0.008349, 1.118730) * wide;
    // Keep diffuse tones linear and roll highlights into SDR white.
    float hi = max(rgb.r, max(rgb.g, rgb.b));
    if (hi > 100.0) {
        float top = max(203.0, light(vec3(peak)).r);
        float t = min(1.0, (hi - 100.0) / (top - 100.0));
        float mapped = 100.0 + 103.0 * t / (t + (1.0 - t) * 103.0 / (top - 100.0));
        rgb *= mapped / hi;
    }
    rgb = clamp(rgb / 203.0, 0.0, 1.0);
    pixel = vec4(mix(rgb * 12.92, 1.055 * pow(rgb, vec3(1.0 / 2.4)) - 0.055,
                     greaterThan(rgb, vec3(0.0031308))), 1.0);
}
