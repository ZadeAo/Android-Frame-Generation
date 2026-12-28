#version 450

layout(set = 0, binding = 0) uniform sampler2D tex;
layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;

void main() {
    // 非 sRGB 交换链：逐位直出，alpha 固定不透明。
    vec4 c = texture(tex, vUV);
    outColor = vec4(c.rgb, 1.0);
}
