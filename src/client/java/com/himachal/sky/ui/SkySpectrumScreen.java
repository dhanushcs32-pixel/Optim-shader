package com.himachal.sky.ui;

import com.himachal.sky.render.SkySpectrumController;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.function.DoubleConsumer;
import java.util.function.Function;

public class SkySpectrumScreen extends Screen {
    private final SkySpectrumController controller;

    public SkySpectrumScreen(SkySpectrumController controller) {
        super(Text.literal("Himachal Sky Spectrum"));
        this.controller = controller;
    }

    @Override
    protected void init() {
        int panelW = 240;
        int x = (this.width - panelW) / 2;
        int y = 36;
        int step = 24;

        // Sync World Time toggle
        addDrawableChild(ButtonWidget.builder(
            Text.literal("Sync World Time: " + (controller.syncWorldTime ? "ON" : "OFF")),
            btn -> {
                controller.syncWorldTime = !controller.syncWorldTime;
                btn.setMessage(Text.literal("Sync World Time: " + (controller.syncWorldTime ? "ON" : "OFF")));
            }
        ).dimensions(x, y, panelW, 20).build());
        y += step;

        // Cloud Genus cycle button (all 12 real-world cloud types)
        String[] names = SkySpectrumController.GENUS_NAMES;
        addDrawableChild(ButtonWidget.builder(
            Text.literal("Cloud Type: " + names[controller.cloudGenus % names.length]),
            btn -> {
                controller.cloudGenus = (controller.cloudGenus + 1) % names.length;
                btn.setMessage(Text.literal("Cloud Type: " + names[controller.cloudGenus]));
            }
        ).dimensions(x, y, panelW, 20).build());
        y += step;

        // Time of Day (0..24h)
        addDrawableChild(new FloatSlider(
            x, y, panelW, 20,
            controller.timeHours / 24.0,
            v -> String.format("Time: %02d:%02d", (int) (v * 24.0) % 24, (int) ((v * 24.0 * 60.0) % 60)),
            v -> {
                controller.syncWorldTime = false;
                controller.timeHours = (float) (v * 24.0);
            }
        ));
        y += step;

        // Cloud Coverage
        addDrawableChild(new FloatSlider(
            x, y, panelW, 20,
            controller.cloudCoverage,
            v -> String.format("Cloud Coverage: %.0f%%", v * 100.0),
            v -> controller.cloudCoverage = (float) v
        ));
        y += step;

        // Cloud Density
        addDrawableChild(new FloatSlider(
            x, y, panelW, 20,
            (controller.cloudDensity - 0.01) / 0.11,
            v -> String.format("Cloud Density: %.3f", 0.01 + v * 0.11),
            v -> controller.cloudDensity = (float) (0.01 + v * 0.11)
        ));
        y += step;

        // Haze Density
        addDrawableChild(new FloatSlider(
            x, y, panelW, 20,
            controller.hazeDensity,
            v -> String.format("Haze Density: %.0f%%", v * 100.0),
            v -> controller.hazeDensity = (float) v
        ));
        y += step;

        // Cloud Altitude
        addDrawableChild(new FloatSlider(
            x, y, panelW, 20,
            (controller.cloudAltLow - 128.0) / 292.0,
            v -> String.format("Cloud Altitude: %.0f m", 128.0 + v * 292.0),
            v -> controller.cloudAltLow = (float) (128.0 + v * 292.0)
        ));
        y += step + 4;

        // Mood Presets row
        int halfW = (panelW - 4) / 2;
        addDrawableChild(ButtonWidget.builder(Text.literal("Midday"), b -> { controller.applyPreset("midday"); clearAndInit(); })
            .dimensions(x, y, halfW, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Golden Sunset"), b -> { controller.applyPreset("golden"); clearAndInit(); })
            .dimensions(x + halfW + 4, y, halfW, 20).build());
        y += step;

        addDrawableChild(ButtonWidget.builder(Text.literal("Overcast"), b -> { controller.applyPreset("overcast"); clearAndInit(); })
            .dimensions(x, y, halfW, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Night"), b -> { controller.applyPreset("night"); clearAndInit(); })
            .dimensions(x + halfW + 4, y, halfW, 20).build());
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private static class FloatSlider extends SliderWidget {
        private final Function<Double, String> labelFn;
        private final DoubleConsumer onChange;

        FloatSlider(int x, int y, int w, int h, double initial, Function<Double, String> labelFn, DoubleConsumer onChange) {
            super(x, y, w, h, Text.literal(labelFn.apply(Math.max(0.0, Math.min(1.0, initial)))), Math.max(0.0, Math.min(1.0, initial)));
            this.labelFn = labelFn;
            this.onChange = onChange;
        }

        @Override
        protected void updateMessage() {
            setMessage(Text.literal(labelFn.apply(this.value)));
        }

        @Override
        protected void applyValue() {
            onChange.accept(this.value);
        }
    }
}
