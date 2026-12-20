#version 300 es
precision highp float;

uniform sampler2D uInput;
uniform float uPeakLuminanceNits;
uniform float uBrightness;
in vec2 vTexCoord;
out vec4 outColor;

// GLSL matrices are column-major. These columns produce the standard
// Rec.709 linear RGB -> Rec.2020 linear RGB transform when multiplied.
const mat3 REC709_TO_BT2020 = mat3(
    0.6274040, 0.0690970, 0.0163916,
    0.3292820, 0.9195400, 0.0880132,
    0.0433136, 0.0113612, 0.8955950
);

vec3 decodeBt709(vec3 encoded) {
    vec3 low = encoded / 4.5;
    vec3 high = pow(max((encoded + 0.099) / 1.099, vec3(0.0)), vec3(1.0 / 0.45));
    return mix(low, high, step(vec3(0.081), encoded));
}

vec3 encodePq(vec3 nits) {
    const float m1 = 2610.0 / 16384.0;
    const float m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = 2413.0 / 128.0;
    const float c3 = 2392.0 / 128.0;
    vec3 y = clamp(nits / 10000.0, 0.0, 1.0);
    vec3 p = pow(y, vec3(m1));
    return pow((c1 + c2 * p) / (1.0 + c3 * p), vec3(m2));
}

void main() {
    vec3 sdr = clamp(texture(uInput, vTexCoord).rgb, 0.0, 1.0);
    vec3 linear709 = decodeBt709(sdr);

    // SDR diffuse white is referenced to 100 nits. The exposure control
    // changes scene luminance; peak sets the asymptotic HDR highlight limit.
    float peak = clamp(uPeakLuminanceNits, 100.0, 1000.0);
    float exposure = exp2(clamp(uBrightness, -2.0, 2.0));
    vec3 sourceNits = linear709 * (100.0 * exposure);

    // A monotonic highlight shoulder preserves 100-nit reference white
    // at neutral exposure and approaches the selected peak without a hard clip.
    vec3 mappedNits = peak * sourceNits / max(sourceNits + vec3(peak - 100.0), vec3(0.0001));
    mappedNits = clamp(mappedNits, 0.0, peak);

    vec3 linear2020 = max(REC709_TO_BT2020 * mappedNits, vec3(0.0));
    outColor = vec4(encodePq(linear2020), 1.0);
}
