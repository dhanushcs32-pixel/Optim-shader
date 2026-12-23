package com.optim.shader.mixin;

import com.optim.shader.OptimShaderClient;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.hud.InGameOverlayRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Disables vanilla Minecraft's tiled underwater.png overlay when OptimWaterPass is active,
 * while restoring it cleanly if the user selects Vanilla water mode (W:Van).
 */
@Mixin(InGameOverlayRenderer.class)
public class InGameOverlayRendererMixin {
    @Inject(method = "renderUnderwaterOverlay", at = @At("HEAD"), cancellable = true)
    private static void optim$cancelVanillaUnderwaterOverlay(MinecraftClient client, MatrixStack matrices, CallbackInfo ci) {
        if (client != null && client.world != null
                && client.world.getRegistryKey() == World.OVERWORLD
                && OptimShaderClient.SPECTRUM != null && OptimShaderClient.SPECTRUM.waterMode != 2) {
            ci.cancel();
        }
    }
}