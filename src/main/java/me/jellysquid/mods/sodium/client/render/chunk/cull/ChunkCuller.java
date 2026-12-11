package me.jellysquid.mods.sodium.client.render.chunk.cull;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import me.jellysquid.mods.sodium.client.util.math.FrustumExtended;
import net.minecraft.client.renderer.chunk.SetVisibility;
import net.minecraft.util.math.Vec3d;

public interface ChunkCuller {
    IntArrayList computeVisible(Vec3d cameraPos, FrustumExtended frustum, int frame, boolean spectator);

    void onSectionStateChanged(int x, int y, int z, SetVisibility occlusionData);
    void onSectionRenderStateChanged(int x, int y, int z, boolean renderable);
    void onSectionLoaded(int x, int y, int z, int id);
    void onSectionUnloaded(int x, int y, int z);

    /**
     * Applies the same XZ fog plane that the render-list pass uses. Sections beyond it are
     * still traversed and marked visible, but are not returned by {@link #computeVisible}.
     */
    void setFogCulling(boolean enabled, double cutoffSq);

    boolean isSectionVisible(int x, int y, int z);
}
