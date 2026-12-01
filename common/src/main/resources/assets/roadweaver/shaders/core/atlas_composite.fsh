#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D TerrainColor;
uniform sampler2D TerrainDepth;
uniform sampler2D OverlayColor;
uniform sampler2D OverlayDepth;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 terrain = texture(TerrainColor, texCoord).rgb;
    float terrainDepth = texture(TerrainDepth, texCoord).r;
    float overlayDepth = texture(OverlayDepth, texCoord).r;
    vec4 overlay = texture(OverlayColor, texCoord);
    fragColor = vec4(mix(terrain, overlay.rgb, overlayDepth <= terrainDepth ? overlay.a : 0.0), 1.0);
}

