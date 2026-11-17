package me.jellysquid.mods.sodium.client.render.chunk.shader;

import me.jellysquid.mods.sodium.client.gl.shader.ShaderBindingPoint;

public class ChunkShaderBindingPoints {
    public static final ShaderBindingPoint POSITION = new ShaderBindingPoint(0);
    public static final ShaderBindingPoint COLOR = new ShaderBindingPoint(1);
    public static final ShaderBindingPoint TEX_COORD = new ShaderBindingPoint(2);
    public static final ShaderBindingPoint LIGHT_COORD = new ShaderBindingPoint(3);

    public static final ShaderBindingPoint MODEL_OFFSET = new ShaderBindingPoint(4);

    // Iris/OptiFine extended chunk attributes. Keep in sync with the Oculus-side program binds;
    // 5..9 are the current contract (A-01 will move mc_Entity/mc_midTexCoord/at_tangent/at_midBlock
    // to 10/11/12/13; NORMAL stays at 5).
    public static final ShaderBindingPoint NORMAL = new ShaderBindingPoint(5);
    public static final ShaderBindingPoint TANGENT = new ShaderBindingPoint(6);
    public static final ShaderBindingPoint MID_TEX_COORD = new ShaderBindingPoint(7);
    public static final ShaderBindingPoint BLOCK_ID = new ShaderBindingPoint(8);
    public static final ShaderBindingPoint MID_BLOCK = new ShaderBindingPoint(9);
}
