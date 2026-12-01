#version 330
#extension GL_ARB_separate_shader_objects : require

layout(std140) uniform AtlasPlayerRegion {
    vec2 RegionOffset;
    vec2 RegionSize;
};
uniform sampler2D MapColor;
uniform sampler2D TerrainDepth;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec2 uv = RegionOffset + texCoord * RegionSize;
    fragColor = texture(MapColor, uv);
    gl_FragDepth = 1.0 - texture(TerrainDepth, uv).r;
}

