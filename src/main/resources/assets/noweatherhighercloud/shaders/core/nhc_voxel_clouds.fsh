#version 330

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec4 CloudOffset; // xyz = camera-relative grid origin, w = overcast factor (0 = clear, 1 = fully overcast)
    vec4 Params;      // x = box thickness (blocks), y = fade end distance, z = cell size (blocks), w = max tower height (blocks)
    vec4 LodDepth;    // Distant Horizons LoD depth: x = scale, y = bias, z = near, w = far; z = 0: not available
    vec2 ScreenSize;
};

// Distant Horizons' LoD depth texture; only read when LodDepth.z > 0
// (otherwise a dummy view is bound)
uniform sampler2D DhDepth;

in vec4 vertexColor;

out vec4 fragColor;

// view distance (along the camera's forward axis) stored in DH's depth buffer,
// or a huge value where DH drew nothing. scale/bias normalize DH's current
// depth direction to e = 0 (far plane, empty) .. 1 (near plane); empty texels
// come out as exactly 0 or below. working with e instead of 1 - e keeps full
// float precision for distant terrain.
float lodViewDist(vec2 uv) {
    float e = texture(DhDepth, uv).r * LodDepth.x + LodDepth.y;
    if (e <= 0.0) {
        return 1.0e9;
    }
    return LodDepth.z * LodDepth.w / (LodDepth.w * e + LodDepth.z * (1.0 - e));
}

void main() {
    // terrain and entities occlude the clouds through the hardware depth test.
    // DH composites its LoD terrain into the color buffer without touching the
    // main depth buffer, so that one is tested here. DH uses its own clip
    // planes, which makes raw depth values incomparable: compare physical view
    // distances instead (gl_FragCoord.w is 1 / clip w, and clip w is the view
    // distance for any perspective projection, view bobbing included).
    if (LodDepth.z > 0.0 && lodViewDist(gl_FragCoord.xy / ScreenSize) * gl_FragCoord.w < 1.0) {
        discard;
    }
    fragColor = vertexColor;
}
