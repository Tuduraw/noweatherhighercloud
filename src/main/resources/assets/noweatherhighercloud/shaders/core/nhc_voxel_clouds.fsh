#version 330

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec3 CloudOffset;
    vec3 CellSize;
    vec4 Params;   // x = box thickness (blocks), y = fade end distance, z = seed, w = max tower height (blocks)
    vec4 Weather;  // x = overcast factor (0 = clear, 1 = fully overcast)
    vec4 DhInfo;   // x = framebuffer width, y = framebuffer height, z = LoD depth available (1) or not (0), w = LoD depth is reverse-Z (1) or forward-Z (0)
    vec4 Occlusion; // x = world near, y = world far, z = LoD near, w = LoD far (-1 = unknown)
    mat4 WorldProj; // the world projection the depth attachment was written with
};

// the main depth buffer (terrain, entities). hardware depth testing is OFF
// for this pass because the pass draws with an extended-far-plane projection
// whose window depths are not comparable with the buffer's, so the shader
// compares depths manually instead.
uniform sampler2D SceneDepth;
// Distant Horizons' LoD depth texture. the OpenGL engine's buffer is
// REVERSE_Z (empty = 0.0, near = 1.0) unless an Iris shaderpack forces
// FORWARD_Z - the opposite of the main depth buffer - so DhInfo.w carries
// the 1.0 - x conversion factor. when DH is absent the renderer binds a
// dummy view and sets DhInfo.z = 0, so the sampler is never read.
uniform sampler2D DhDepth;

in vec4 vertexColor;
in vec3 vViewPos;

out vec4 fragColor;

void main() {
    vec2 screenUv = gl_FragCoord.xy / DhInfo.xy;
    // window depth of this fragment in the WORLD projection's space, i.e.
    // directly comparable with both depth buffers. the pass draws with an
    // extended-far projection (the world far plane is clamped by the
    // render-distance/LoD setup), so gl_FragCoord.z lives in a different
    // depth space - re-project the view-space position (vViewPos: pos is
    // camera-relative and ModelViewMat is the rotation-only position matrix)
    // with the world projection instead. fragments beyond the world far
    // plane come out with cloudZ > 1 and only survive against empty depth.
    vec4 clip = WorldProj * vec4(vViewPos, 1.0);
    float cloudZ = clip.z / clip.w * 0.5 + 0.5;
    // Occlusion.x <= 0: the world projection could not be parsed into a
    // near/far pair (a mod handed us a non-perspective matrix), so neither
    // linearization below is possible - fall back to unoccluded clouds
    // instead of comparing depths from an unknown space.
    if (Occlusion.x > 0.0) {
        // physical view distance of this fragment: linearize the world
        // projection's forward-Z window depth with that projection's own
        // near/far
        float cloudDist = Occlusion.x + cloudZ * (Occlusion.y - Occlusion.x);
        // DH composites LoD terrain into the color buffer with depth test
        // NONE and depth write OFF, so the main depth buffer never contains
        // LoD depth and the hardware depth test cannot see LoD mountains.
        // DH's own depth buffer, however, was written with DH's projection:
        // a copy of the world projection with the clip planes rewritten to
        // DH's near/far (DH's far = its LoD radius, typically several times
        // the world far), so its raw window depths are NOT comparable with
        // cloudZ - comparing them directly discards clouds that are actually
        // in front of the LoD surface (the reported straight-line split
        // through the cloud deck). linearize both sides to physical view
        // distances with their own near/far pairs first; that comparison is
        // projection-space independent and also works beyond the world far
        // plane, where LoD terrain can still exist.
        if (DhInfo.z > 0.5 && Occlusion.z > 0.0) {
            float lodWin = texture(DhDepth, screenUv).r;
            lodWin = mix(lodWin, 1.0 - lodWin, DhInfo.w);
            // ~1.0 = empty (nothing rendered in that pixel): no occluder
            if (lodWin < 0.9995) {
                float lodDist = Occlusion.z + lodWin * (Occlusion.w - Occlusion.z);
                if (lodDist < cloudDist) {
                    discard;
                }
            }
        }
        // manual main-depth occlusion (hardware depth testing is off for
        // this pass): SceneDepth holds forward-Z window depths written with
        // the same world projection. 1.0 = nothing drawn = no occlusion.
        float sceneWin = texture(SceneDepth, screenUv).r;
        if (sceneWin < 1.0) {
            float sceneDist = Occlusion.x + sceneWin * (Occlusion.y - Occlusion.x);
            if (sceneDist < cloudDist) {
                discard;
            }
        }
    }
    fragColor = vertexColor;
}
