package me.jellysquid.mods.sodium.client.render.chunk.format;

import me.jellysquid.mods.sodium.client.render.chunk.format.hfp.HFPModelVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.hfp.HFPModelVertexTypePBR;
import me.jellysquid.mods.sodium.client.render.chunk.format.sfp.SFPModelVertexType;
import me.jellysquid.mods.sodium.client.render.chunk.format.sfp.SFPModelVertexTypePBR;
import me.jellysquid.mods.sodium.client.render.chunk.format.xhfp.XHFPModelVertexType;

public class DefaultModelVertexFormats {
    public static final HFPModelVertexType MODEL_VERTEX_HFP = new HFPModelVertexType();
    public static final SFPModelVertexType MODEL_VERTEX_SFP = new SFPModelVertexType();

    /**
     * HFP plus the OptiFine/Iris attributes. Selected by shader mods; the vanilla path never
     * uses it because it costs extra vertex bandwidth and per-quad normal/tangent work.
     */
    public static final XHFPModelVertexType MODEL_VERTEX_XHFP = new XHFPModelVertexType();

    // PBR vertex formats for shader packs
    // public static final HFPModelVertexTypePBR MODEL_VERTEX_HFP_PBR = new HFPModelVertexTypePBR();
    // public static final SFPModelVertexTypePBR MODEL_VERTEX_SFP_PBR = new SFPModelVertexTypePBR();
}
