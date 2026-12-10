package com.optim.shader.mixin;

import com.optim.shader.OptimShaderClient;
import com.optim.shader.render.SkySpectrumController;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.render.BackgroundRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Synchronizes Overworld horizon/underwater fog and captures biome-interpolated Nether fog
 * so Nether volumetric cavern haze blends seamlessly across every Nether biome.
 */
@Mixin(BackgroundRenderer.class)
public class BackgroundRendererMixin {
    @Shadow private static float red;
    @Shadow private static float green;
    @Shadow private static float blue;

    @Inject(method = "render", at = @At("TAIL"))
    private static void optimshader$syncTerrainFog(
            Camera camera, float tickDelta, ClientWorld world,
            int viewDistance, float skyDarkness, CallbackInfo ci) {
        if (world == null) return;
        SkySpectrumController spec = OptimShaderClient.SPECTRUM;
        if (spec == null) return;

        if (world.getRegistryKey() == World.NETHER) {
            if (camera.getSubmersionType() == CameraSubmersionType.NONE) {
                spec.activeNetherFogColor.set(red, green, blue);
                spec.netherFogReady = true;
            }
            return;
        }

        if (world.getRegistryKey() == World.END) {
            if (camera.getSubmersionType() == CameraSubmersionType.NONE) {
                red   = 0.005f;
                green = 0.008f;
                blue  = 0.015f;
                RenderSystem.clearColor(red, green, blue, 0.0f);
            }
            return;
        }

        if (world.getRegistryKey() != World.OVERWORLD) return;
        if (!spec.fogColorReady) return;

        CameraSubmersionType submersion = camera.getSubmersionType();
        if (submersion == CameraSubmersionType.WATER) {
            red   = spec.activeUnderwaterFogColor.x;
            green = spec.activeUnderwaterFogColor.y;
            blue  = spec.activeUnderwaterFogColor.z;
            RenderSystem.clearColor(red, green, blue, 0.0f);
            return;
        }
        if (submersion != CameraSubmersionType.NONE) return;

        red   = spec.activeFogColor.x;
        green = spec.activeFogColor.y;
        blue  = spec.activeFogColor.z;
        RenderSystem.clearColor(red, green, blue, 0.0f);
    }
}