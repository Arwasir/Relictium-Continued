package me.jellysquid.mods.sodium.mixin.features.particle.alloc;

import me.jellysquid.mods.sodium.client.render.particle.ParticleRenderScratch;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.entity.Entity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Removes the per-particle allocations from the vanilla particle render path.
 *
 * <p>Vanilla allocates a {@code Vec3d[4]} plus five {@code Vec3d} instances for every particle on
 * every frame, and a {@code BlockPos} for every light lookup. With an explosion producing hundreds
 * of particles this dominated the young generation. The vertex stream written here is identical:
 * same positions, texture coordinates, colour and lightmap values, only computed with floats and
 * shared scratch storage.</p>
 */
@Mixin(Particle.class)
public abstract class MixinParticle {
    @Shadow protected World world;

    @Shadow protected double prevPosX;
    @Shadow protected double prevPosY;
    @Shadow protected double prevPosZ;
    @Shadow protected double posX;
    @Shadow protected double posY;
    @Shadow protected double posZ;

    @Shadow protected float particleScale;
    @Shadow protected float particleAngle;
    @Shadow protected float prevParticleAngle;
    @Shadow protected float particleRed;
    @Shadow protected float particleGreen;
    @Shadow protected float particleBlue;
    @Shadow protected float particleAlpha;
    @Shadow protected int particleTextureIndexX;
    @Shadow protected int particleTextureIndexY;
    @Shadow protected TextureAtlasSprite particleTexture;

    @Shadow public abstract int getBrightnessForRender(float partialTick);

    @Inject(method = "renderParticle", at = @At("HEAD"), cancellable = true)
    private void relictium$renderParticle(BufferBuilder buffer, Entity entityIn, float partialTicks,
                                          float rotationX, float rotationZ, float rotationYZ,
                                          float rotationXY, float rotationXZ, CallbackInfo ci) {
        float u0 = (float) this.particleTextureIndexX / 16.0F;
        float u1 = u0 + 0.0624375F;
        float v0 = (float) this.particleTextureIndexY / 16.0F;
        float v1 = v0 + 0.0624375F;
        float scale = 0.1F * this.particleScale;

        if (this.particleTexture != null) {
            u0 = this.particleTexture.getMinU();
            u1 = this.particleTexture.getMaxU();
            v0 = this.particleTexture.getMinV();
            v1 = this.particleTexture.getMaxV();
        }

        float x = (float) (this.prevPosX + (this.posX - this.prevPosX) * (double) partialTicks - Particle.interpPosX);
        float y = (float) (this.prevPosY + (this.posY - this.prevPosY) * (double) partialTicks - Particle.interpPosY);
        float z = (float) (this.prevPosZ + (this.posZ - this.prevPosZ) * (double) partialTicks - Particle.interpPosZ);

        int light = this.getBrightnessForRender(partialTicks);
        int lightU = light >> 16 & 65535;
        int lightV = light & 65535;

        float[] vertices = ParticleRenderScratch.VERTICES;

        vertices[0] = -rotationX * scale - rotationXY * scale;
        vertices[1] = -rotationZ * scale;
        vertices[2] = -rotationYZ * scale - rotationXZ * scale;

        vertices[3] = -rotationX * scale + rotationXY * scale;
        vertices[4] = rotationZ * scale;
        vertices[5] = -rotationYZ * scale + rotationXZ * scale;

        vertices[6] = rotationX * scale + rotationXY * scale;
        vertices[7] = rotationZ * scale;
        vertices[8] = rotationYZ * scale + rotationXZ * scale;

        vertices[9] = rotationX * scale - rotationXY * scale;
        vertices[10] = -rotationZ * scale;
        vertices[11] = rotationYZ * scale - rotationXZ * scale;

        if (this.particleAngle != 0.0F) {
            float angle = this.particleAngle + (this.particleAngle - this.prevParticleAngle) * partialTicks;
            float half = angle * 0.5F;
            float q0 = MathHelper.cos(half);
            float qs = MathHelper.sin(half);
            float qx = qs * (float) Particle.cameraViewDir.x;
            float qy = qs * (float) Particle.cameraViewDir.y;
            float qz = qs * (float) Particle.cameraViewDir.z;
            float qq = qx * qx + qy * qy + qz * qz;
            float q0q0 = q0 * q0;

            for (int i = 0; i < 12; i += 3) {
                float vx = vertices[i];
                float vy = vertices[i + 1];
                float vz = vertices[i + 2];

                float dot = vx * qx + vy * qy + vz * qz;

                float rx = vx * (2.0F * dot) + vx * (q0q0 - qq) + (qy * vz - qz * vy) * (2.0F * q0);
                float ry = vy * (2.0F * dot) + vy * (q0q0 - qq) + (qz * vx - qx * vz) * (2.0F * q0);
                float rz = vz * (2.0F * dot) + vz * (q0q0 - qq) + (qx * vy - qy * vx) * (2.0F * q0);

                vertices[i] = rx;
                vertices[i + 1] = ry;
                vertices[i + 2] = rz;
            }
        }

        buffer.pos((double) (x + vertices[0]), (double) (y + vertices[1]), (double) (z + vertices[2]))
                .tex((double) u1, (double) v1).color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(lightU, lightV).endVertex();
        buffer.pos((double) (x + vertices[3]), (double) (y + vertices[4]), (double) (z + vertices[5]))
                .tex((double) u1, (double) v0).color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(lightU, lightV).endVertex();
        buffer.pos((double) (x + vertices[6]), (double) (y + vertices[7]), (double) (z + vertices[8]))
                .tex((double) u0, (double) v0).color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(lightU, lightV).endVertex();
        buffer.pos((double) (x + vertices[9]), (double) (y + vertices[10]), (double) (z + vertices[11]))
                .tex((double) u0, (double) v1).color(this.particleRed, this.particleGreen, this.particleBlue, this.particleAlpha)
                .lightmap(lightU, lightV).endVertex();

        ci.cancel();
    }

    @Inject(method = "getBrightnessForRender", at = @At("HEAD"), cancellable = true)
    private void relictium$getBrightnessForRender(float partialTick, CallbackInfoReturnable<Integer> cir) {
        BlockPos.MutableBlockPos pos = ParticleRenderScratch.LIGHT_POS;
        pos.setPos(this.posX, this.posY, this.posZ);

        cir.setReturnValue(this.world.isBlockLoaded(pos) ? this.world.getCombinedLight(pos, 0) : 0);
    }
}
