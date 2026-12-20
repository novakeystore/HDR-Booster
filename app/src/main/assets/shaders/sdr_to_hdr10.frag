#version 300 es
precision highp float;

uniform sampler2D uInput;
uniform float uPeakLuminanceNits;
uniform float uBrightness;
in vec2 vTexCoord;
out vec4 outColor;

const mat3 REC709_TO_BT2020 = mat3(
    0.6274040, 0.0690970, 0.0163916,
    0.3292820, 0.9195400, 0.0880132,
    0.0433136, 0.0113612, 0.8955950
);

vec3 decodeBt709(vec3 encoded) {
    return mix(encoded / 4.5,
               pow((encoded + 0.099) / 1.099, vec3(1.0 / 0.45)),
               step(vec3(0.081), encoded));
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
    vec3 sdr = texture(uInput, vTexCoord).rgb;
    vec3 linear709 = decodeBt709(clamp(sdr, 0.0, 1.0));

    // SDR reference white is treated as 100 nits. Brightness is an
    // exposure multiplier; peak luminance controls the output highlight range.
    float peak = clamp(uPeakLuminanceNits, 100.0, 1000.0);
    float exposure = exp2(clamp(uBrightness, -2.0, 2.0));
    vec3 sceneNits = linear709 * 100.0 * exposure;

    // Soft shoulder maps the brightest SDR values into the requested HDR peak.
    float shoulder = max(peak - 100.0, 1.0);
    sceneNits = sceneNits * (1.0 + sceneNits / (shoulder * shoulder)) /
                (1.0 + sceneNits / shoulder);
    sceneNits = clamp(sceneNits, 0.0, peak);

    vec3 linear2020 = REC709_TO_BT2020 * sceneNits;
    outColor = vec4(encodePq(linear2020), 1.0);
}
