package com.optim.shader.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.optim.shader.OptimShaderClient;
import com.optim.shader.render.SkySpectrumController;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.BackgroundRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BackgroundRenderer.class)
public class BackgroundRendererMixin {
    @Shadow private static float red;
    @Shadow private static float green;
    @Shadow private static float blue;

    private static boolean optimshader$hasVisionImpairment(Camera camera) {
        if (camera != null && camera.getFocusedEntity() instanceof LivingEntity living) {
            return living.hasStatusEffect(StatusEffects.BLINDNESS) || living.hasStatusEffect(StatusEffects.DARKNESS);
        }
        return false;
    }

    @Inject(method = "render", at = @At("TAIL"))
    private static void optimshader$syncTerrainFog(
            Camera camera, float tickDelta, ClientWorld world,
            int viewDistance, float skyDarkness, CallbackInfo ci) {
        if (world == null) return;
        SkySpectrumController spec = OptimShaderClient.SPECTRUM;
        if (spec == null) return;

        if (world.getRegistryKey() == World.NETHER) {
            spec.onNonOverworldFrame();
            if (camera.getSubmersionType() == CameraSubmersionType.NONE) {
                spec.activeNetherFogColor.set(red, green, blue);
            }
            return;
        }

        if (world.getRegistryKey() == World.END) {
            spec.onNonOverworldFrame();
            if (camera.getSubmersionType() == CameraSubmersionType.NONE && !optimshader$hasVisionImpairment(camera)) {
                red   = 0.005f;
                green = 0.008f;
                blue  = 0.015f;
                RenderSystem.clearColor(red, green, blue, 0.0f);
            }
            return;
        }
        if (world.getRegistryKey() != World.OVERWORLD) return;
        OptimShaderClient.prepareOverworldFog(world, camera, tickDelta);
        if (!spec.fogColorReady || optimshader$hasVisionImpairment(camera)) return;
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

    @Inject(method = "applyFog", at = @At("TAIL"))
    private static void optimshader$disableEndVacuumFog(
            Camera camera, BackgroundRenderer.FogType fogType, float viewDistance,
            boolean thickFog, float tickDelta, CallbackInfo ci) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.world == null) return;
        if (client.world.getRegistryKey() != World.END) return;
        if (camera.getSubmersionType() != CameraSubmersionType.NONE) return;
        if (camera.getFocusedEntity() instanceof LivingEntity living) {
            if (living.hasStatusEffect(StatusEffects.BLINDNESS) || living.hasStatusEffect(StatusEffects.DARKNESS)) {
                return;
            }
        }
        RenderSystem.setShaderFogStart(10000.0f);
        RenderSystem.setShaderFogEnd(20000.0f);
    }
}