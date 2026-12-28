#version 450

layout(set = 0, binding = 0) uniform sampler2D tex;
layout(location = 0) in vec2 vUV;
layout(location = 0) out vec4 outColor;

void main() {
    // sRGB 交换链会在写入时做 linear -> sRGB 编码，这里先做近似解码以保持原始像素值。
    vec3 c = texture(tex, vUV).rgb;
    outColor = vec4(pow(c, vec3(2.2)), 1.0);
}
