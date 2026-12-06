package com.himachal.sky.mixin;

import com.himachal.sky.HimachalSkyClient;
import com.himachal.sky.render.SkySpectrumController;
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
 * Synchronizes Minecraft's vanilla terrain horizon fog color with Himachal Sky's
 * twilight/night/storm horizon so distant chunks never glow bright orange after sunset.
 */
@Mixin(BackgroundRenderer.class)
public class BackgroundRendererMixin {
    @Shadow private static float red;
    @Shadow private static float green;
    @Shadow private static float blue;

    @Inject(method = "render", at = @At("TAIL"))
    private static void himachalsky$syncTerrainFog(
            Camera camera, float tickDelta, ClientWorld world,
            int viewDistance, float skyDarkness, CallbackInfo ci) {
        if (world == null || world.getRegistryKey() != World.OVERWORLD) return;
        if (camera.getSubmersionType() != CameraSubmersionType.NONE) return;

        SkySpectrumController spec = HimachalSkyClient.SPECTRUM;
        if (spec == null || !spec.fogColorReady) return;

        red   = spec.activeFogColor.x;
        green = spec.activeFogColor.y;
        blue  = spec.activeFogColor.z;
        RenderSystem.clearColor(red, green, blue, 0.0f);
    }
}
