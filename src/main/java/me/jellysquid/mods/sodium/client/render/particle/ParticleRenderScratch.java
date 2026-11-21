package me.jellysquid.mods.sodium.client.render.particle;

import net.minecraft.util.math.BlockPos;

/**
 * Scratch storage for the allocation-free particle renderer.
 *
 * <p>Only the client thread touches this: {@code Particle.renderParticle} and
 * {@code Particle.getBrightnessForRender} are called from the render loop. The scratch avoids the
 * per-particle {@code Vec3d[4]} and {@code BlockPos} allocations vanilla makes on every frame.</p>
 */
public final class ParticleRenderScratch {
    public static final float[] VERTICES = new float[12];
    public static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();

    private ParticleRenderScratch() {
    }
}
