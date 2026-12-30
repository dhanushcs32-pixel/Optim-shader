package com.optim.shader;

import com.optim.shader.render.SkyRenderer;
import com.optim.shader.render.SkySpectrumController;
import com.optim.shader.ui.SkySpectrumScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

public class OptimShaderClient implements ClientModInitializer {
    public static final SkySpectrumController SPECTRUM = new SkySpectrumController();
    private static final SkyRenderer SKY_RENDERER = new SkyRenderer(SPECTRUM);
    private static KeyBinding openMenuKey;

    public static boolean isMenuKey(int keyCode, int scanCode) {
        return openMenuKey != null && openMenuKey.matchesKey(keyCode, scanCode);
    }

    public static String getMenuKeyLabel() {
        return (openMenuKey != null) ? openMenuKey.getBoundKeyLocalizedText().getString() : "K";
    }

    public static void prepareOverworldFog(ClientWorld world, net.minecraft.client.render.Camera camera, float tickDelta) {
        if (world != null && world.getRegistryKey() == World.OVERWORLD) {
            SKY_RENDERER.prepareOverworldFog(world, camera, tickDelta);
        }
    }

    private static boolean isSupportedWorld(ClientWorld world) {
        if (world == null) return false;
        var key = world.getRegistryKey();
        return key == World.OVERWORLD || key == World.NETHER || key == World.END;
    }

    @Override
    public void onInitializeClient() {
        SKY_RENDERER.preloadAsync();
        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.optimshader.spectrum_menu",
            InputUtil.Type.KEYSYM,
            GLFW.GLFW_KEY_K,
            "category.optimshader"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.currentScreen == null && client.world != null) {
                com.optim.shader.render.OptimConfig.enforceGraphicsCompatibility(client, SPECTRUM, true);
            }
            while (openMenuKey.wasPressed()) {
                if (client.player != null && client.world != null) {
                    client.setScreen(new SkySpectrumScreen(SPECTRUM));
                }
            }
        });

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            com.optim.shader.render.OptimConfig.initIfNeeded(SPECTRUM);
            com.optim.shader.render.OptimConfig.enforceGraphicsCompatibility(client, SPECTRUM, false);
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            if (client.currentScreen instanceof SkySpectrumScreen screen) {
                screen.flushConfigIfDirty();
            }
            try { SKY_RENDERER.destroy(); } catch (Throwable ignored) {}
        });

        WorldRenderEvents.BEFORE_ENTITIES.register(context -> {
            if (!isSupportedWorld(context.world())) return;
            SKY_RENDERER.render(context);
        });

        WorldRenderEvents.AFTER_ENTITIES.register(context -> {
            if (!isSupportedWorld(context.world())) return;
            SKY_RENDERER.onAfterEntities(context);
        });

        WorldRenderEvents.AFTER_TRANSLUCENT.register(context -> {
            if (!isSupportedWorld(context.world())) return;
            SKY_RENDERER.onAfterTranslucent(context);
        });
    }
}