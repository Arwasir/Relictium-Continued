package me.jellysquid.mods.sodium.common.util;

import me.jellysquid.mods.sodium.client.world.VanillaFluidBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockLiquid;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.IFluidBlock;
import repack.joml.Vector3d;

/**
 * Contains methods stripped from BlockState or FluidState that didn't actually need to be there. Technically these
 * could be a mixin to Block or Fluid, but that's annoying while not actually providing any benefit.
 */
public class WorldUtil {

    public static Vector3d getVelocity(IBlockAccess world, BlockPos pos, IBlockState thizz) {
        return getVelocity(world, pos, thizz, new Vector3d(), new BlockPos.MutableBlockPos());
    }

    /**
     * Allocation-free variant for the chunk-build worker. The caller owns both
     * scratch objects; this method returns {@code dest} for convenience.
     */
    public static Vector3d getVelocity(IBlockAccess world, BlockPos pos, IBlockState thizz,
                                       Vector3d dest, BlockPos.MutableBlockPos scratch) {
        dest.zero();

        final int x = pos.getX();
        final int y = pos.getY();
        final int z = pos.getZ();

        int decay = getEffectiveFlowDecay(world, scratch.setPos(x, y, z), thizz);

        for (EnumFacing dire : DirectionUtil.HORIZONTAL_DIRECTIONS) {
            int adjX = x + dire.getXOffset();
            int adjZ = z + dire.getZOffset();

            int adjDecay = getEffectiveFlowDecay(world, scratch.setPos(adjX, y, adjZ), thizz);

            if (adjDecay < 0) {
                if (!world.getBlockState(scratch.setPos(adjX, y, adjZ)).getMaterial().blocksMovement()) {
                    adjDecay = getEffectiveFlowDecay(world, scratch.setPos(adjX, y - 1, adjZ), thizz);

                    if (adjDecay >= 0) {
                        adjDecay -= (decay - 8);
                        dest.add((adjX - x) * adjDecay, 0, (adjZ - z) * adjDecay);
                    }
                }
            } else {
                adjDecay -= decay;
                dest.add((adjX - x) * adjDecay, 0, (adjZ - z) * adjDecay);
            }
        }

        IBlockState state = world.getBlockState(scratch.setPos(x, y, z));
        if (state.getValue(BlockLiquid.LEVEL) >= 8) {
            if (thizz.isSideSolid(world, scratch.setPos(x, y, z - 1), EnumFacing.NORTH)
                    || thizz.isSideSolid(world, scratch.setPos(x, y, z + 1), EnumFacing.SOUTH)
                    || thizz.isSideSolid(world, scratch.setPos(x - 1, y, z), EnumFacing.WEST)
                    || thizz.isSideSolid(world, scratch.setPos(x + 1, y, z), EnumFacing.EAST)
                    || thizz.isSideSolid(world, scratch.setPos(x, y + 1, z + 1), EnumFacing.NORTH)
                    || thizz.isSideSolid(world, scratch.setPos(x - 1, y + 1, z), EnumFacing.SOUTH)
                    || thizz.isSideSolid(world, scratch.setPos(x - 1, y + 1, z), EnumFacing.WEST)
                    || thizz.isSideSolid(world, scratch.setPos(x + 1, y + 1, z), EnumFacing.EAST)) {
                dest.normalize().add(0.0D, -6.0D, 0.0D);
            }
        }

        if (dest.x == 0 && dest.y == 0 && dest.z == 0)
            return dest.zero();
        return dest.normalize();
    }

    /**
     * Returns true if any block in a 3x3x3 cube is not the same fluid and not an opaque full cube.
     * Equivalent to FluidState::method_15756 in modern.
     */
    public static boolean method_15756(IBlockAccess world, BlockPos pos, Fluid fluid) {
        for (int i = 0; i < 2; ++i) {
            for (int j = 0; j < 2; ++j) {
                IBlockState block = world.getBlockState(pos);
                if (!block.isOpaqueCube() && getFluid(block) != fluid) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Returns fluid height as a percentage of the block; 0 is none and 1 is full.
     */
    public static float getFluidHeight(Fluid fluid, int meta) {
        return fluid == null ? 0 : 1 - BlockLiquid.getLiquidHeightPercent(meta);
    }

    /**
     * Returns the flow decay but converts values indicating falling liquid (values >=8) to their effective source block
     * value of zero
     */
    public static int getEffectiveFlowDecay(IBlockAccess world, BlockPos pos, IBlockState thiz) {
        IBlockState state = world.getBlockState(pos);
        if (state.getMaterial() != thiz.getMaterial()) {
            return -1;
        } else {
            int decay = state.getValue(BlockLiquid.LEVEL);
            return decay >= 8 ? 0 : decay;
        }
    }

    // I believe forge mappings in modern say BreakableBlock, while yarn says TransparentBlock.
    // I have a sneaking suspicion isOpaque is neither, but it works for now
    public static boolean shouldDisplayFluidOverlay(IBlockState block) {
        return !block.getMaterial().isOpaque() || block.getMaterial() == Material.LEAVES;
    }

    public static Fluid getFluid(IBlockState b) {
        IFluidBlock fluidBlock = toFluidBlock(b.getBlock());
        return fluidBlock != null ? fluidBlock.getFluid() : null;
    }

    /**
     * Equivalent to method_15748 in 1.16.5
     */
    public static boolean isEmptyOrSame(Fluid fluid, Fluid otherFluid) {
        return otherFluid == null || fluid == otherFluid;
    }

    /**
     * Equivalent to method_15749 in 1.16.5
     */
    public static boolean method_15749(IBlockAccess world, Fluid thiz, BlockPos pos, EnumFacing dir) {
        IBlockState b = world.getBlockState(pos);
        Fluid f = getFluid(b);
        if (f == thiz) {
            return false;
        }
        if (dir == EnumFacing.UP) {
            return true;
        }
        return b.getMaterial() != Material.ICE && b.isSideSolid(world, pos, dir);
    }

    public static IFluidBlock toFluidBlock(Block block) {
        if(block instanceof VanillaFluidBlock) {
            return ((VanillaFluidBlock) block).getFakeFluidBlock();
        } else if(block instanceof IFluidBlock) {
            return (IFluidBlock)block;
        } else {
            return null;
        }
    }

    public static Fluid getFluidOfBlock(Block block) {
        IFluidBlock fluidBlock = toFluidBlock(block);
        return fluidBlock != null ? fluidBlock.getFluid() : null;
    }
}