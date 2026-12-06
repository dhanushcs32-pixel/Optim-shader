package com.himachal.sky;

import com.himachal.sky.render.SkyRenderer;
import com.himachal.sky.render.SkySpectrumController;
import com.himachal.sky.ui.SkySpectrumScreen;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

public class HimachalSkyClient implements ClientModInitializer {
    public static final SkySpectrumController SPECTRUM = new SkySpectrumController();
    private static final SkyRenderer SKY_RENDERER = new SkyRenderer(SPECTRUM);
    private static KeyBinding openMenuKey;

    @Override
    public void onInitializeClient() {
        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
            "key.himachalsky.spectrum_menu",
            InputUtil.Type.KEYSYM,
            GLFW.GLFW_KEY_K,
            "category.himachalsky"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openMenuKey.wasPressed()) {
                client.setScreen(new SkySpectrumScreen(SPECTRUM));
            }
        });

        WorldRenderEvents.BEFORE_ENTITIES.register(context -> {
            if (context.world() == null || context.world().getRegistryKey() != World.OVERWORLD) return;
            SKY_RENDERER.render(context);
        });

        WorldRenderEvents.AFTER_ENTITIES.register(context -> {
            if (context.world() == null || context.world().getRegistryKey() != World.OVERWORLD) return;
            SKY_RENDERER.onAfterEntities(context);
        });

        WorldRenderEvents.AFTER_TRANSLUCENT.register(context -> {
            if (context.world() == null || context.world().getRegistryKey() != World.OVERWORLD) return;
            SKY_RENDERER.onAfterTranslucent(context);
        });
    }
}
