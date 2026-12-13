#version 330

#moj_import <minecraft:dynamictransforms.glsl>

// the world Projection UBO block (identical layout to vanilla's
// projection.glsl), declared here so VoxelCloudRenderer can bind its own
// buffer: a copy of the world projection with the far plane extended to
// clouds.renderDistance. the world far plane is clamped by the
// render-distance/LoD setup (e.g. Distant Horizons clamps it to its LoD
// radius), which would clip the cloud disk before the fade even starts.
layout(std140) uniform Projection {
    mat4 ProjMat;
};

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec3 CloudOffset;
    vec3 CellSize;
    vec4 Params;   // x = box thickness (blocks), y = fade end distance, z = seed, w = max tower height (blocks)
    vec4 Weather;  // x = overcast factor (0 = clear, 1 = overcast)
    vec4 DhInfo;   // x = framebuffer width, y = framebuffer height, z = LoD depth available (1) or not (0), w = LoD depth is reverse-Z (1) or forward-Z (0)
    vec4 Occlusion; // x = world near, y = world far, z = LoD near, w = LoD far (-1 = unknown); used by the fragment shader to linearize both depth sources to view distances (declared here too so the block layout matches)
    mat4 WorldProj; // the world projection the depth attachment was written with
};

uniform isamplerBuffer VoxelData;

out float vertexDistance;
out vec4 vertexColor;
out vec3 vViewPos;

const vec3[] vertices = vec3[](
    // Bottom face
    vec3(1, 0, 0),
    vec3(1, 0, 1),
    vec3(0, 0, 1),
    vec3(0, 0, 0),
    // Top face
    vec3(0, 1, 0),
    vec3(0, 1, 1),
    vec3(1, 1, 1),
    vec3(1, 1, 0),
    // North face
    vec3(0, 0, 0),
    vec3(0, 1, 0),
    vec3(1, 1, 0),
    vec3(1, 0, 0),
    // South face
    vec3(1, 0, 1),
    vec3(1, 1, 1),
    vec3(0, 1, 1),
    vec3(0, 0, 1),
    // West face
    vec3(0, 0, 1),
    vec3(0, 1, 1),
    vec3(0, 1, 0),
    vec3(0, 0, 0),
    // East face
    vec3(1, 0, 0),
    vec3(1, 1, 0),
    vec3(1, 1, 1),
    vec3(1, 0, 1)
);

void main() {
    int quadVertex = gl_VertexID % 4;
    int index = (gl_VertexID / 4) * 4;

    int cellX = texelFetch(VoxelData, index).r;
    int cellZ = texelFetch(VoxelData, index + 1).r;
    int dirAndFlags = texelFetch(VoxelData, index + 2).r;
    int extra = texelFetch(VoxelData, index + 3).r;
    int direction = dirAndFlags & 7;
    int level = (dirAndFlags >> 3) & 7;
    // fourth texel: cumulonimbus tower level (bits 0-2)
    int tower = extra & 7;
    cellX = (cellX << 1) | ((dirAndFlags >> 7) & 1);
    cellZ = (cellZ << 1) | ((dirAndFlags >> 6) & 1);

    vec3 faceVertex = vertices[(direction * 4) + quadVertex];

    // box spans from the layer bottom (y = 0) up to topY; towers extend it
    float baseTop = Params.x * (float(level) + 1.0) / 8.0;
    float topY = baseTop + (float(tower) / 7.0) * Params.w;

    vec3 pos = vec3(
        faceVertex.x * CellSize.x + float(cellX) * CellSize.x,
        faceVertex.y * topY,
        faceVertex.z * CellSize.z + float(cellZ) * CellSize.z
    ) + CloudOffset;
    // pos is camera-relative and ModelViewMat is the rotation-only position
    // matrix, so this is exactly the view-space position the projection
    // consumes - the fragment shader re-projects it with the world projection
    // to obtain a window depth comparable with the depth buffers
    vec4 viewPos = ModelViewMat * vec4(pos, 1.0);
    vViewPos = viewPos.xyz;
    gl_Position = ProjMat * viewPos;

    // distance fade to avoid a hard pop at the render-distance border.
    // smoothstep curve (t*t*(3-2t)): the alpha eases out to zero with a flat
    // slope at the fade end, so distant cells dissolve instead of reaching a
    // visible opacity cliff. the grid radius always covers fadeEnd (see
    // MAX_RANGE / cellSize scaling), so nothing is cut off before alpha = 0.
    vertexDistance = length(pos);
    float fadeEnd = max(Params.y, 64.0);
    float fadeT = clamp((fadeEnd - vertexDistance) / (fadeEnd * 0.35), 0.0, 1.0);
    float fade = fadeT * fadeT * (3.0 - 2.0 * fadeT);

    // flat single color like vanilla, except bottom faces: they darken with the
    // box height (tall cumulonimbus towers get properly dark undersides), and
    // the whole underside gets an extra darkening pass while overcast so stormy
    // clouds never show the strong clear-sky white. CloudColor.rgb arrives
    // pre-tinted by the CPU with the single global overcast factor.
    float overcast = Weather.x;
    float heightNorm = clamp(topY / max(Params.x + Params.w, 1.0), 0.0, 1.0);
    float shade = 1.0;
    if (direction == 0 /* DOWN */) {
        shade = clamp(1.0 - overcast * 0.30 - heightNorm * mix(0.38, 0.42, overcast), 0.0, 1.0);
    }

    vertexColor = vec4(CloudColor.rgb * shade, CloudColor.a * fade);
}
