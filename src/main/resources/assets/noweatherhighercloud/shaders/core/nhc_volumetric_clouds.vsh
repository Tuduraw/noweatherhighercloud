#version 330

out vec2 vNdc;

void main() {
    // fullscreen triangle: vertices (0,0), (2,0), (0,2) in a 0..2 space
    vec2 pos = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vNdc = pos * 2.0 - 1.0;
    gl_Position = vec4(vNdc, 0.0, 1.0);
}
