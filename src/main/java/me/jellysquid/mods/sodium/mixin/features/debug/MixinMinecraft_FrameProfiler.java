package me.jellysquid.mods.sodium.mixin.features.debug;

import me.jellysquid.mods.sodium.client.util.FrameProfiler;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MixinMinecraft_FrameProfiler {
    @Unique
    private long relictium$tickStart;

    @Unique
    private long relictium$presentStart;

    @Inject(method = "runGameLoop", at = @At("HEAD"))
    private void relictium$frameStart(CallbackInfo ci) {
        FrameProfiler.frameStart();
    }

    @Inject(method = "runGameLoop", at = @At("RETURN"))
    private void relictium$frameEnd(CallbackInfo ci) {
        FrameProfiler.frameEnd();
    }

    /**
     * Client tick cost, summed over every tick that runs in the frame (up to 10 while catching up).
     */
    @Inject(method = "runTick", at = @At("HEAD"))
    private void relictium$tickStart(CallbackInfo ci) {
        this.relictium$tickStart = FrameProfiler.begin();
    }

    @Inject(method = "runTick", at = @At("RETURN"))
    private void relictium$tickEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK, this.relictium$tickStart);
    }

    /**
     * Display.update() plus the window-resize check: the buffer swap / present cost.
     */
    @Inject(method = "updateDisplay", at = @At("HEAD"))
    private void relictium$presentStart(CallbackInfo ci) {
        this.relictium$presentStart = FrameProfiler.begin();
    }

    @Inject(method = "updateDisplay", at = @At("RETURN"))
    private void relictium$presentEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.PRESENT, this.relictium$presentStart);
    }
}
