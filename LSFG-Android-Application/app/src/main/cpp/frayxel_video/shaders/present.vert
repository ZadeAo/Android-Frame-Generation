#version 450

layout(location = 0) out vec2 vUV;

void main() {
    // 全屏三角形：覆盖 [-1, 1]^2，避免额外顶点缓冲。
    vec2 uv = vec2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
    vUV = uv;
    gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
}
