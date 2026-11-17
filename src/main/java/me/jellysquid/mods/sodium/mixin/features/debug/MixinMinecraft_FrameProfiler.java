package me.jellysquid.mods.sodium.mixin.features.debug;

import me.jellysquid.mods.sodium.client.util.FrameProfiler;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MixinMinecraft_FrameProfiler {
    @Inject(method = "runGameLoop", at = @At("HEAD"))
    private void relictium$frameStart(CallbackInfo ci) {
        FrameProfiler.frameStart();
    }

    @Inject(method = "runGameLoop", at = @At("RETURN"))
    private void relictium$frameEnd(CallbackInfo ci) {
        FrameProfiler.frameEnd();
    }
}
