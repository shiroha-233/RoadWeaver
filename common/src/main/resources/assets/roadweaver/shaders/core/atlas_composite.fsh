#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D TerrainDepth;
uniform sampler2D OverlayColor;
uniform sampler2D OverlayDepth;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    float terrainDepth = texture(TerrainDepth, texCoord).r;
    float overlayDepth = texture(OverlayDepth, texCoord).r;
    if (overlayDepth > terrainDepth) {
        discard;
    }
    fragColor = texture(OverlayColor, texCoord);
}

