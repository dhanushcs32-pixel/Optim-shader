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
        if (mc.world.getRainGradient(tickDelta) <= 0.0f) return;
        SkySpectrumController spec = OptimShaderClient.SPECTRUM;
        if (spec == null || !spec.fogColorReady) return;

        float nf = spec.activeNightFactor;
        float td = spec.activeTwilightDark;
        float sf = spec.activeSunsetFactor;
        float df = spec.activeDuskFactor;
        float dark = Math.max(nf, td * 0.85f);

        net.minecraft.util.math.BlockPos camBp = net.minecraft.util.math.BlockPos.ofFloored(cameraX, cameraY, cameraZ);
        boolean isSnowing = (mc.world.getBiome(camBp).value().getPrecipitation(camBp)
            == net.minecraft.world.biome.Biome.Precipitation.SNOW);

        float r = isSnowing ? (0.96f + 0.04f * sf) : (0.72f + 0.10f * sf + 0.04f * df);
        float g = isSnowing ? (0.97f - 0.04f * sf) : (0.78f - 0.06f * sf - 0.06f * df);
        float b = isSnowing ? (1.00f - 0.08f * sf) : (0.86f - 0.14f * sf + 0.02f * df);

        // Smoothly dim raindrops at dusk/night, and lift dark vanilla-night rain during manual daytime
        float dim;
        float manualLift = 0.0f;
        if (!spec.syncWorldTime) {
            float manualDark = Math.max(dark - spec.activeVanillaNight * 0.85f, 0.0f);
            dim = 1.0f - 0.74f * manualDark;
            manualLift = Math.max(spec.activeVanillaNight - dark, 0.0f);
        } else {
            dim = 1.0f - 0.18f * dark;
        }
        float liftMul = 1.0f + manualLift * 1.45f;
        float cap = (manualLift > 0.01f) ? 2.4f : 1.0f;
        float lf = spec.activeLightningFlash;
        r = Math.min(cap, r * dim * liftMul * (1.0f - 0.18f * nf) + lf * 0.55f);
        g = Math.min(cap, g * dim * liftMul * (1.0f - 0.06f * nf) + lf * 0.62f);
        b = Math.min(cap, b * dim * liftMul * (1.0f + 0.16f * nf) + lf * 0.78f);
        float alpha = isSnowing
            ? Math.min(0.95f, (0.92f - 0.14f * dark) + lf * 0.12f)
            : Math.min(0.88f, (0.72f - 0.24f * dark) + lf * 0.18f);
        RenderSystem.setShaderColor(r, g, b, alpha);
    }

    @Inject(method = "renderWeather", at = @At("RETURN"))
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