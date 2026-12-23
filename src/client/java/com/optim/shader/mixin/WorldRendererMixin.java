package com.optim.shader.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.optim.shader.OptimShaderClient;
import com.optim.shader.render.SkySpectrumController;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.world.World;
import net.minecraft.client.util.math.MatrixStack;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(WorldRenderer.class)
public class WorldRendererMixin {
    @Inject(method = "renderClouds", at = @At("HEAD"), cancellable = true)
    private void optim$cancelVanillaClouds(
        MatrixStack matrices,
        Matrix4f matrix4f,
        Matrix4f matrix4f2,
        float tickDelta,
        double cameraX,
        double cameraY,
        double cameraZ,
        CallbackInfo ci
    ) {
        ci.cancel();
    }

    /**
     * Synchronizes vanilla rain/snow brightness and color with Optim Shader's live sky time
     * so raindrops never glow bright white during night, dusk, or manual K-menu presets.
     */
    @Inject(method = "renderWeather", at = @At("HEAD"))
    private void optim$tintWeatherStart(
        LightmapTextureManager manager,
        float tickDelta,
        double cameraX,
        double cameraY,
        double cameraZ,
        CallbackInfo ci
    ) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.world == null || mc.world.getRegistryKey() != World.OVERWORLD) return;
        SkySpectrumController spec = OptimShaderClient.SPECTRUM;
        if (spec == null || !spec.fogColorReady) return;

        float nf = spec.activeNightFactor;
        float td = spec.activeTwilightDark;
        float sf = spec.activeSunsetFactor;
        float df = spec.activeDuskFactor;
        float dark = Math.max(nf, td * 0.85f);

        float r = 0.72f + 0.10f * sf + 0.04f * df;
        float g = 0.78f - 0.06f * sf - 0.06f * df;
        float b = 0.86f - 0.14f * sf + 0.02f * df;

        // Smoothly dim raindrops into soft moonlit blue-slate at dusk & night
        float dim;
        if (!spec.syncWorldTime) {
            float manualDark = Math.max(dark - spec.activeVanillaNight * 0.85f, 0.0f);
            dim = 1.0f - 0.74f * manualDark;
        } else {
            dim = 1.0f - 0.18f * dark;
        }
        float lf = spec.activeLightningFlash;
        r = Math.min(1.0f, r * dim * (1.0f - 0.18f * nf) + lf * 0.55f);
        g = Math.min(1.0f, g * dim * (1.0f - 0.06f * nf) + lf * 0.62f);
        b = Math.min(1.0f, b * dim * (1.0f + 0.16f * nf) + lf * 0.78f);
        float alpha = Math.min(0.88f, (0.72f - 0.24f * dark) + lf * 0.18f);
        RenderSystem.setShaderColor(r, g, b, alpha);
    }

    @Inject(method = "renderWeather", at = @At("TAIL"))
    private void optim$tintWeatherEnd(
        LightmapTextureManager manager,
        float tickDelta,
        double cameraX,
        double cameraY,
        double cameraZ,
        CallbackInfo ci
    ) {
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
    }
}