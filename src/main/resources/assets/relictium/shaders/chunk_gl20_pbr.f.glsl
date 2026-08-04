#version 110

varying vec4 v_Color;
varying vec2 v_TexCoord;
varying vec2 v_LightCoord;
varying vec3 v_Normal;
varying vec3 v_Tangent;
varying vec3 v_Bitangent;

uniform sampler2D u_BlockTex;
uniform sampler2D u_LightTex;

#ifdef USE_FOG
varying float v_FragDistance;
uniform vec4 u_FogColor;
#endif

#ifdef USE_FOG_EXP2
uniform float u_FogDensity;

float getFogFactor() {
    float dist = v_FragDistance * u_FogDensity;
    return 1.0 / exp2(dist * dist);
}
#endif

#ifdef USE_FOG_LINEAR
uniform float u_FogLength;
uniform float u_FogEnd;

float getFogFactor() {
    return (u_FogEnd - v_FragDistance) / u_FogLength;
}
#endif

void main() {
    vec4 sampleBlockTex = texture2D(u_BlockTex, v_TexCoord);
    vec4 sampleLightTex = texture2D(u_LightTex, v_LightCoord);

    vec4 diffuseColor = sampleBlockTex * sampleLightTex * v_Color;

    #ifdef USE_FOG
        float fogFactor = clamp(getFogFactor(), 0.0, 1.0);
        gl_FragColor = mix(u_FogColor, diffuseColor, fogFactor);
        gl_FragColor.a = diffuseColor.a;
    #else
        gl_FragColor = diffuseColor;
    #endif
}
