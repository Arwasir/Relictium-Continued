#version 110

attribute vec3 a_Pos;
attribute vec4 a_Color;
attribute vec2 a_TexCoord;
attribute vec2 a_LightCoord;
attribute vec3 a_Normal;
attribute vec4 a_Tangent;

varying vec4 v_Color;
varying vec2 v_TexCoord;
varying vec2 v_LightCoord;
varying vec3 v_Normal;
varying vec3 v_Tangent;
varying vec3 v_Bitangent;

#ifdef USE_FOG
varying float v_FragDistance;
#endif

uniform mat4 u_ModelViewProjectionMatrix;
uniform mat4 u_ModelViewMatrix;
uniform mat4 u_ProjectionMatrix;
uniform vec3 u_ModelScale;
uniform vec2 u_TextureScale;
uniform vec3 u_ChunkOffset;
uniform vec3 u_CameraPosition;

attribute vec4 d_ModelOffset;

void main() {
    vec3 pos = (a_Pos * u_ModelScale) + d_ModelOffset.xyz;

    #ifdef USE_FOG
        v_FragDistance = length(pos);
    #endif

    gl_Position = u_ModelViewProjectionMatrix * vec4(pos, 1.0);

    v_Color = a_Color;
    v_TexCoord = a_TexCoord * u_TextureScale;
    v_LightCoord = a_LightCoord;

    // Transform normal to view space
    v_Normal = normalize((u_ModelViewMatrix * vec4(a_Normal, 0.0)).xyz);

    // Compute TBN matrix for normal mapping
    v_Tangent = normalize((u_ModelViewMatrix * vec4(a_Tangent.xyz, 0.0)).xyz);
    v_Bitangent = cross(v_Normal, v_Tangent) * a_Tangent.w;
}
