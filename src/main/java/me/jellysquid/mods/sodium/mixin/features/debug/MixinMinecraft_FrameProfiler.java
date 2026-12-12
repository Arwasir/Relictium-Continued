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
    private long relictium$phaseStart;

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
        FrameProfiler.endTick(this.relictium$tickStart);
    }

    // TEMPORARY [TICK]: scheduledExecutables precedes the catch-up loop.
    @Inject(method = "runGameLoop", at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Timer;updateTimer()V", shift = At.Shift.AFTER))
    private void relictium$tasksStart(CallbackInfo ci) {
        this.relictium$phaseStart = FrameProfiler.begin();
    }

    @Inject(method = "runGameLoop", at = @At(value = "INVOKE", target = "Lnet/minecraft/profiler/Profiler;endSection()V", ordinal = 0))
    private void relictium$tasksEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TASKS, this.relictium$phaseStart);
    }

    // The five calls are disjoint; no vanilla profiler or redirect is needed.
    @Inject(method = "runTick", at = {
            @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/WorldClient;updateEntities()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/audio/SoundHandler;update()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/WorldClient;tick()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/ParticleManager;updateEffects()V")
    }, require = 5)
    private void relictium$phaseStart(CallbackInfo ci) {
        this.relictium$phaseStart = FrameProfiler.begin();
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V", shift = At.Shift.AFTER))
    private void relictium$texturesEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK_TEXTURES, this.relictium$phaseStart);
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/WorldClient;updateEntities()V", shift = At.Shift.AFTER))
    private void relictium$entitiesEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK_ENTITIES, this.relictium$phaseStart);
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/audio/SoundHandler;update()V", shift = At.Shift.AFTER))
    private void relictium$soundEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK_SOUND, this.relictium$phaseStart);
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/WorldClient;tick()V", shift = At.Shift.AFTER))
    private void relictium$worldEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK_WORLD, this.relictium$phaseStart);
    }

    @Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/ParticleManager;updateEffects()V", shift = At.Shift.AFTER))
    private void relictium$particlesEnd(CallbackInfo ci) {
        FrameProfiler.add(FrameProfiler.TICK_PARTICLES, this.relictium$phaseStart);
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
