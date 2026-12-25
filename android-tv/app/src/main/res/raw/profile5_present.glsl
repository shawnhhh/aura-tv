#version 300 es
#extension GL_EXT_YUV_target : require
precision highp float;
uniform highp __samplerExternal2DY2YEXT sourceFrame;
uniform highp sampler2D colors;
uniform mat4 transform;
in highp vec2 uv;
out vec4 pixel;
void main() {
    vec2 p = (transform * vec4(uv, 0.0, 1.0)).xy;
    vec3 yuv = clamp(texture(sourceFrame, p).rgb, 0.0, 1.0);
    vec2 centered = 2.0 * yuv.yz - 1.0;
    vec2 c = 16.0 * (1.0 + sign(centered) * sqrt(abs(centered)));
    float slice = min(31.0, floor(c.y));
    vec2 base = (vec2(c.x + 33.0 * slice, yuv.x * 64.0) + 0.5) / vec2(1089.0, 65.0);
    pixel = mix(texture(colors, base), texture(colors, base + vec2(1.0 / 33.0, 0.0)), c.y - slice);
}
