package com.optim.shader.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.optim.shader.OptimShaderClient;
import com.optim.shader.render.SkySpectrumController;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.particle.ParticleManager;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ParticleManager.class)
public class ParticleManagerMixin {
    @Inject(
        method = "renderParticles",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;setShaderColor(FFFF)V",
            shift = At.Shift.AFTER
        ),
        require = 0
    )
    private void optim$tintNightParticles(
            LightmapTextureManager lightmapTextureManager, Camera camera, float tickDelta, CallbackInfo ci) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null || mc.world.getRegistryKey() != World.OVERWORLD) return;
        SkySpectrumController spec = OptimShaderClient.SPECTRUM;
        if (spec == null || !spec.fogColorReady) return;

        float dark = Math.max(spec.activeNightFactor, spec.activeTwilightDark * 0.85f);
        float lf = spec.activeLightningFlash;
        if (!spec.syncWorldTime && dark > 0.02f) {
            float manualDark = Math.max(dark - spec.activeVanillaNight * 0.85f, 0.0f);
            if (manualDark > 0.01f) {
                float dim = 1.0f - 0.76f * manualDark;
                float r = dim * (1.0f - 0.16f * spec.activeNightFactor) + lf * 0.45f;
                float g = dim * (1.0f - 0.08f * spec.activeNightFactor) + lf * 0.50f;
                float b = dim * (1.0f + 0.08f * spec.activeNightFactor) + lf * 0.60f;
                RenderSystem.setShaderColor(Math.min(1.0f, r), Math.min(1.0f, g), Math.min(1.0f, b), 1.0f);
            }
        } else if (spec.activeRainStrength > 0.10f && dark > 0.15f) {
            float rainDim = 1.0f - 0.22f * dark * Math.min(1.0f, spec.activeRainStrength);
            float lift = lf * 0.35f;
            RenderSystem.setShaderColor(Math.min(1.0f, rainDim + lift), Math.min(1.0f, rainDim + lift), Math.min(1.0f, rainDim + lift), 1.0f);
        }
    }

    @Inject(method = "renderParticles", at = @At("RETURN"), require = 0)
    private void optim$resetParticleTint(
            LightmapTextureManager lightmapTextureManager, Camera camera, float tickDelta, CallbackInfo ci) {
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
    }
}