package me.jellysquid.mods.sodium.mixin.core.frustum;

import me.jellysquid.mods.sodium.client.util.math.FrustumExtended;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.AxisAlignedBB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(Frustum.class)
public abstract class MixinFrustum implements FrustumExtended {
    @Shadow
    @Final
    private ClippingHelper clippingHelper;

    @Shadow
    private double x;

    @Shadow
    private double y;

    @Shadow
    private double z;

    @Shadow
    public abstract boolean isBoxInFrustum(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);

    @Override
    public boolean fastAabbTest(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        // Oculus and other mods subclass Frustum to change culling. Those subclasses must
        // keep their own isBoxInFrustum() semantics; the fast path is only for the vanilla
        // main-camera Frustum. (Oculus's shadow frustums override fastAabbTest() directly,
        // so they never reach this method anyway.)
        if (!Frustum.class.equals(this.getClass())) {
            return this.isBoxInFrustum(minX, minY, minZ, maxX, maxY, maxZ);
        }

        // Frustum.isBoxInFrustum() subtracts the camera position before testing the
        // clipping planes; keep the same camera-relative space here.
        double minXc = (double) minX - this.x;
        double minYc = (double) minY - this.y;
        double minZc = (double) minZ - this.z;
        double maxXc = (double) maxX - this.x;
        double maxYc = (double) maxY - this.y;
        double maxZc = (double) maxZ - this.z;

        float[][] planes = this.clippingHelper.frustum;

        for (int i = 0; i < 6; i++) {
            float[] plane = planes[i];

            // The box is outside this plane only if its farthest corner along the
            // plane normal is on the negative side. Checking that single corner is
            // equivalent to checking all eight, but much cheaper.
            double px = plane[0] >= 0.0F ? maxXc : minXc;
            double py = plane[1] >= 0.0F ? maxYc : minYc;
            double pz = plane[2] >= 0.0F ? maxZc : minZc;

            if ((double) plane[0] * px + (double) plane[1] * py + (double) plane[2] * pz + (double) plane[3] <= 0.0D) {
                return false;
            }
        }

        return true;
    }

    /**
     * @author XFactHD (ported by embeddedt)
     * @reason Avoid passing infinite extents box into optimized frustum code.
     * This is a port of <a href="https://github.com/MinecraftForge/MinecraftForge/pull/9407">PR #9407</a>
     */
    @Overwrite
    public boolean isBoundingBoxInFrustum(AxisAlignedBB box) {
        if(box.equals(TileEntity.INFINITE_EXTENT_AABB))
            return true;
        return this.isBoxInFrustum(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
    }
}
