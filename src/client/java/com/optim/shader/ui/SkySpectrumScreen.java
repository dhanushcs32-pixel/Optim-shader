package com.optim.shader.ui;

import com.optim.shader.render.SkySpectrumController;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

import java.util.function.DoubleConsumer;
import java.util.function.Function;

/**
 * Optim Shader Settings & Creative-Only 2D Funnel Sky Spectrum UI (K hotkey).
 * Pure ASCII labels for cross-platform UTF-8 build safety.
 */
public class SkySpectrumScreen extends Screen {
    private final SkySpectrumController controller;

    private boolean creativeMode = false;
    private int cardX, cardY, cardW, cardH;
    private int funX, funY, funW, funH;
    private boolean draggingFunnel = false;
    private boolean configDirty = false;

    private FloatSlider timeSlider;
    private FloatSlider moodSlider;
    private ButtonWidget playBtn;
    private ButtonWidget syncBtn;
    private ButtonWidget genusBtn;
    private ButtonWidget stormBtn;
    private boolean lastUiPlay = false;
    private boolean lastUiSync = true;
    private boolean lastUiStorm = false;
    private int lastUiGenus = -1;

    private void syncToggleLabels() {
        if (playBtn != null) playBtn.setMessage(Text.literal(controller.playCycle ? "Pause" : "Play"));
        if (syncBtn != null) syncBtn.setMessage(Text.literal("Sync:" + (controller.syncWorldTime ? "ON" : "OFF")));
        if (stormBtn != null) stormBtn.setMessage(Text.literal("Stm:" + (controller.testStormFront ? "ON" : "OFF")));
        if (genusBtn != null) {
            String[] names = SkySpectrumController.GENUS_NAMES;
            genusBtn.setMessage(Text.literal(names[controller.cloudGenus % names.length]));
        }
        lastUiPlay = controller.playCycle;
        lastUiSync = controller.syncWorldTime;
        lastUiStorm = controller.testStormFront;
        lastUiGenus = controller.cloudGenus;
    }

    private static final int FUNNEL_COLS = 58;
    private static final int FUNNEL_ROWS = 14;
    private static int[] cachedFunnelLut = null;

    public SkySpectrumScreen(SkySpectrumController controller) {
        super(Text.literal("Optim Shader (K)"));
        this.controller = controller;
    }

    @Override
    protected void init() {
        creativeMode = SkySpectrumController.isCreativePlayer();
        draggingFunnel = false;
        timeSlider = null;
        moodSlider = null;
        playBtn = null;
        syncBtn = null;
        genusBtn = null;
        stormBtn = null;

        boolean isFabulous = net.minecraft.client.MinecraftClient.isFabulousGraphicsOrBetter() && controller.waterMode != 2;
        cardW = 248;
        cardH = (creativeMode ? 266 : 76) + (isFabulous ? 12 : 0);
        cardX = (this.width - cardW) / 2;
        cardY = Math.max(8, (this.height - cardH) / 2);

        int pad = 8;
        int x = cardX + pad;
        int innerW = cardW - pad * 2;

        if (!creativeMode) {
            int y = cardY + 34;
            addDrawableChild(new FloatSlider(
                x, y, innerW, 14,
                controller.crepuscularRays,
                v -> String.format("Crepuscular Rays         %.2f", v),
                v -> { controller.crepuscularRays = (float) v; controller.savedCrepuscularRays = (float) v; configDirty = true; }
            ));
            y += 18;

            int eW = (innerW - 9) / 4;
            int ex = x;
            addDrawableChild(ButtonWidget.builder(
                Text.literal("W:" + (controller.waterMode == 0 ? "SSR" : (controller.waterMode == 1 ? "Fst" : "Van"))),
                btn -> { controller.cycleWaterMode(); configDirty = true; com.optim.shader.render.OptimConfig.enforceGraphicsCompatibility(this.client, controller, false); btn.setMessage(Text.literal("W:" + (controller.waterMode == 0 ? "SSR" : (controller.waterMode == 1 ? "Fst" : "Van")))); }
            ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
            addDrawableChild(ButtonWidget.builder(
                Text.literal("FX:" + (controller.terrainFxMode == 0 ? "All" : (controller.terrainFxMode == 1 ? "Cld" : "Off"))),
                btn -> { controller.cycleTerrainFx(); configDirty = true; btn.setMessage(Text.literal("FX:" + (controller.terrainFxMode == 0 ? "All" : (controller.terrainFxMode == 1 ? "Cld" : "Off")))); }
            ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
            addDrawableChild(ButtonWidget.builder(
                Text.literal("GI:" + (controller.giMode != 0 ? "ON" : "OFF")),
                btn -> { controller.cycleGiMode(); configDirty = true; btn.setMessage(Text.literal("GI:" + (controller.giMode != 0 ? "ON" : "OFF"))); }
            ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
            addDrawableChild(ButtonWidget.builder(
                Text.literal("Res:" + controller.getCloudResLabel()),
                btn -> { controller.cycleCloudRes(); configDirty = true; btn.setMessage(Text.literal("Res:" + controller.getCloudResLabel())); }
            ).dimensions(ex, y, innerW - (ex - x), 15).build());
            return;
        }

        int y = cardY + 7;

        // Creative-only Top Header Action Buttons: [Play] [Reroll] [Rnd]
        int playW = 46, rerollW = 48, rndW = 30;
        int bx = cardX + cardW - pad - (playW + rerollW + rndW + 6);
        playBtn = addDrawableChild(ButtonWidget.builder(
            Text.literal(controller.playCycle ? "Pause" : "Play"),
            btn -> {
                controller.togglePlayCycle();
                syncToggleLabels();
            }
        ).dimensions(bx, y - 2, playW, 15).build());
        addDrawableChild(ButtonWidget.builder(
            Text.literal("Reroll"),
            btn -> {
                controller.rerollAutoRegime();
                clearAndInit();
            }
        ).dimensions(bx + playW + 3, y - 2, rerollW, 15).build());
        addDrawableChild(ButtonWidget.builder(
            Text.literal("Rnd"),
            btn -> {
                controller.randomizeSpectrum();
                clearAndInit();
            }
        ).dimensions(bx + playW + rerollW + 6, y - 2, rndW, 15).build());

        // 2D Funnel Spectrum Canvas bounds
        funX = x;
        funY = cardY + 34;
        funW = innerW;
        funH = 54;
        y = funY + funH + 6;

        // 5 Optim Spectrum Sliders
        timeSlider = new FloatSlider(
            x, y, innerW, 14,
            controller.timeNorm,
            v -> String.format("Time (Day -> Night)      %.2f", v),
            v -> {
                controller.scrubTimeNorm((float) v, true);
                syncToggleLabels();
            }
        );
        addDrawableChild(timeSlider);
        y += 16;

        moodSlider = new FloatSlider(
            x, y, innerW, 14,
            controller.spectrumMood,
            v -> String.format("Spectrum Mood (Breadth)  %.2f", v),
            v -> {
                controller.spectrumMood = (float) v;
                controller.customMood = true;
                controller.stopPlayCycle();
                controller.notifySpectrumEdited();
                syncToggleLabels();
            }
        );
        addDrawableChild(moodSlider);
        y += 16;

        addDrawableChild(new FloatSlider(
            x, y, innerW, 14,
            controller.cloudCoverage,
            v -> String.format("Cloud Cover              %.2f", v),
            v -> {
                controller.cloudCoverage = (float) v;
                controller.notifySpectrumEdited();
            }
        ));
        y += 16;

        addDrawableChild(new FloatSlider(
            x, y, innerW, 14,
            (controller.cloudSize - 0.60) / 1.20,
            v -> String.format("Cloud Size               %.2fx", 0.60 + v * 1.20),
            v -> {
                controller.cloudSize = (float) (0.60 + v * 1.20);
                controller.notifySpectrumEdited();
            }
        ));
        y += 16;

        addDrawableChild(new FloatSlider(
            x, y, innerW, 14,
            controller.crepuscularRays,
            v -> String.format("Crepuscular Rays         %.2f", v),
            v -> { controller.crepuscularRays = (float) v; controller.savedCrepuscularRays = (float) v; configDirty = true; }
        ));
        y += 18;

        // Preset Grid (exact Optim layout: 3 + 3 + full-width Night)
        int colW = (innerW - 6) / 3;
        int col3W = innerW - colW * 2 - 6;

        addDrawableChild(ButtonWidget.builder(Text.literal("Hazy Day"),    b -> { controller.applyPreset("hazy_day");    clearAndInit(); }).dimensions(x, y, colW, 15).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Overcast"),    b -> { controller.applyPreset("overcast");    clearAndInit(); }).dimensions(x + colW + 3, y, colW, 15).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Golden"),      b -> { controller.applyPreset("golden");      clearAndInit(); }).dimensions(x + colW * 2 + 6, y, col3W, 15).build());
        y += 17;

        addDrawableChild(ButtonWidget.builder(Text.literal("Sunset Rays"), b -> { controller.applyPreset("sunset_rays"); clearAndInit(); }).dimensions(x, y, colW, 15).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Dusk Break"),  b -> { controller.applyPreset("dusk_break");  clearAndInit(); }).dimensions(x + colW + 3, y, colW, 15).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("Blue Hour"),   b -> { controller.applyPreset("blue_hour");   clearAndInit(); }).dimensions(x + colW * 2 + 6, y, col3W, 15).build());
        y += 17;

        addDrawableChild(ButtonWidget.builder(Text.literal("Night"),       b -> { controller.applyPreset("night");       clearAndInit(); }).dimensions(x, y, innerW, 15).build());
        y += 19;

        // Compact Engine Controls Row 1: Cloud Genus | Sync | Storm
        String[] names = SkySpectrumController.GENUS_NAMES;
        int gW = 126, syW = 50, stW = innerW - gW - syW - 6;
        genusBtn = addDrawableChild(ButtonWidget.builder(
            Text.literal(names[controller.cloudGenus % names.length]),
            btn -> {
                controller.cloudGenus = (controller.cloudGenus + 1) % names.length;
                if (controller.cloudGenus != SkySpectrumController.GENUS_AUTO) {
                    controller.testStormFront = false;
                }
                controller.notifySpectrumEdited();
                syncToggleLabels();
            }
        ).dimensions(x, y, gW, 15).build());
        syncBtn = addDrawableChild(ButtonWidget.builder(
            Text.literal("Sync:" + (controller.syncWorldTime ? "ON" : "OFF")),
            btn -> {
                controller.setSyncWorldTime(!controller.syncWorldTime, this.client != null ? this.client.world : null);
                syncToggleLabels();
            }
        ).dimensions(x + gW + 3, y, syW, 15).build());
        stormBtn = addDrawableChild(ButtonWidget.builder(
            Text.literal("Stm:" + (controller.testStormFront ? "ON" : "OFF")),
            btn -> {
                controller.toggleTestStormFront();
                syncToggleLabels();
            }
        ).dimensions(x + gW + syW + 6, y, stW, 15).build());
        syncToggleLabels();
        y += 17;

        // Compact Engine Controls Row 2: Water | FX | GI | Wet | Res
        int eW = (innerW - 12) / 5;
        int ex = x;
        addDrawableChild(ButtonWidget.builder(
            Text.literal("W:" + (controller.waterMode == 0 ? "SSR" : (controller.waterMode == 1 ? "Fst" : "Van"))),
            btn -> { controller.cycleWaterMode(); configDirty = true; com.optim.shader.render.OptimConfig.enforceGraphicsCompatibility(this.client, controller, false); btn.setMessage(Text.literal("W:" + (controller.waterMode == 0 ? "SSR" : (controller.waterMode == 1 ? "Fst" : "Van")))); }
        ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
        addDrawableChild(ButtonWidget.builder(
            Text.literal("FX:" + (controller.terrainFxMode == 0 ? "All" : (controller.terrainFxMode == 1 ? "Cld" : "Off"))),
            btn -> { controller.cycleTerrainFx(); configDirty = true; btn.setMessage(Text.literal("FX:" + (controller.terrainFxMode == 0 ? "All" : (controller.terrainFxMode == 1 ? "Cld" : "Off")))); }
        ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
        addDrawableChild(ButtonWidget.builder(
            Text.literal("GI:" + (controller.giMode != 0 ? "ON" : "OFF")),
            btn -> { controller.cycleGiMode(); configDirty = true; btn.setMessage(Text.literal("GI:" + (controller.giMode != 0 ? "ON" : "OFF"))); }
        ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
        addDrawableChild(ButtonWidget.builder(
            Text.literal("Wt:" + (controller.wetMode == 1 ? "ON" : (controller.wetMode == 2 ? "OFF" : "Aut"))),
            btn -> { controller.cycleWetMode(); btn.setMessage(Text.literal("Wt:" + (controller.wetMode == 1 ? "ON" : (controller.wetMode == 2 ? "OFF" : "Aut")))); }
        ).dimensions(ex, y, eW, 15).build()); ex += eW + 3;
        addDrawableChild(ButtonWidget.builder(
            Text.literal(controller.getCloudResLabel()),
            btn -> { controller.cycleCloudRes(); configDirty = true; btn.setMessage(Text.literal(controller.getCloudResLabel())); }
        ).dimensions(ex, y, innerW - (ex - x), 15).build());
    }

    private void scrubFunnel(double mouseX, double mouseY) {
        if (!creativeMode) return;
        float nx = (float) Math.max(0.0, Math.min(1.0, (mouseX - funX) / Math.max(funW, 1)));
        float halfH = SkySpectrumController.funnelHalfHeight(nx);
        float relY = (float) ((mouseY - funY) / Math.max(funH, 1));
        float minY = 0.5f - halfH;
        float maxY = 0.5f + halfH;
        float ny = Math.max(0.0f, Math.min(1.0f, (relY - minY) / Math.max(maxY - minY, 1e-4f)));

        controller.spectrumMood = ny;
        controller.customMood = true;
        controller.scrubTimeNorm(nx, true);

        if (timeSlider != null) timeSlider.syncExternal(nx);
        if (moodSlider != null) moodSlider.syncExternal(ny);
        syncToggleLabels();
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (creativeMode && button == 0 && mouseX >= funX && mouseX <= funX + funW && mouseY >= funY && mouseY <= funY + funH) {
            draggingFunnel = true;
            scrubFunnel(mouseX, mouseY);
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (creativeMode && draggingFunnel && button == 0) {
            scrubFunnel(mouseX, mouseY);
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        draggingFunnel = false;
        controller.flushPendingRemoteTime();
        return super.mouseReleased(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (com.optim.shader.OptimShaderClient.isMenuKey(keyCode, scanCode)) {
            this.close();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
        // Keep world crisp & live behind the floating dark card (no full-screen blur!)
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        if (SkySpectrumController.isCreativePlayer() != creativeMode) {
            clearAndInit();
            return;
        }

        // Sleek dark floating Optim panel card
        context.fill(cardX - 1, cardY - 1, cardX + cardW + 1, cardY + cardH + 1, 0xCC2A3A52);
        context.fill(cardX, cardY, cardX + cardW, cardY + cardH, 0xE20C111A);

        String keyLabel = com.optim.shader.OptimShaderClient.getMenuKeyLabel();
        if (net.minecraft.client.MinecraftClient.isFabulousGraphicsOrBetter() && controller.waterMode != 2) {
            context.drawTextWithShadow(this.textRenderer, Text.literal("Switching Fabulous! -> Fancy for water"), cardX + 8, cardY + cardH - 12, 0xFFFFC864);
        }

        if (!creativeMode) {
            context.drawTextWithShadow(this.textRenderer, Text.literal("Optim Shader Settings (" + keyLabel + ")"), cardX + 8, cardY + 8, 0xFFFFFF);
            context.drawTextWithShadow(this.textRenderer, Text.literal("Creative unlocks Sky Picker & Reroll"), cardX + 8, cardY + 21, 0x8BA6C6);
            super.render(context, mouseX, mouseY, delta);
            return;
        }

        // Title + Subtitle (Regime + Wind direction)
        context.drawTextWithShadow(this.textRenderer, Text.literal("Sky Spectrum (" + keyLabel + ")"), cardX + 8, cardY + 8, 0xFFFFFF);
        String regime = (controller.cloudGenus == SkySpectrumController.GENUS_AUTO)
            ? controller.activeRegimeName
            : SkySpectrumController.GENUS_NAMES[controller.cloudGenus % SkySpectrumController.GENUS_NAMES.length];
        if (regime.length() > 26) regime = regime.substring(0, 26);
        context.drawTextWithShadow(this.textRenderer, Text.literal(regime), cardX + 8, cardY + 22, 0x7EC8FF);
        context.drawTextWithShadow(this.textRenderer, Text.literal(String.format("Wind %.0f deg", controller.windAngleDeg)), cardX + cardW - 68, cardY + 22, 0x8BA6C6);

        // 2D Expanding Funnel Spectrum Canvas (exact Optim wedge silhouette)
        context.fill(funX - 1, funY - 1, funX + funW + 1, funY + funH + 1, 0xFF1F2B3D);
        context.fill(funX, funY, funX + funW, funY + funH, 0xFF06090F);

        if (cachedFunnelLut == null) {
            cachedFunnelLut = new int[FUNNEL_COLS * FUNNEL_ROWS];
            for (int ix = 0; ix < FUNNEL_COLS; ix++) {
                float fx = (ix + 0.5f) / FUNNEL_COLS;
                for (int iy = 0; iy < FUNNEL_ROWS; iy++) {
                    float fy = (iy + 0.5f) / FUNNEL_ROWS;
                    cachedFunnelLut[ix * FUNNEL_ROWS + iy] = SkySpectrumController.sampleFunnelArgb(fx, fy);
                }
            }
        }
        for (int ix = 0; ix < FUNNEL_COLS; ix++) {
            float fx = (ix + 0.5f) / FUNNEL_COLS;
            float halfH = SkySpectrumController.funnelHalfHeight(fx);
            int x0 = funX + (ix * funW) / FUNNEL_COLS;
            int x1 = funX + ((ix + 1) * funW) / FUNNEL_COLS;
            int bandTop = funY + (int) ((0.5f - halfH) * funH);
            int bandBot = funY + (int) ((0.5f + halfH) * funH);
            int bandH = Math.max(1, bandBot - bandTop);

            int base = ix * FUNNEL_ROWS;
            for (int iy = 0; iy < FUNNEL_ROWS; iy++) {
                int y0 = bandTop + (iy * bandH) / FUNNEL_ROWS;
                int y1 = bandTop + ((iy + 1) * bandH) / FUNNEL_ROWS;
                context.fill(x0, y0, x1, y1, cachedFunnelLut[base + iy]);
            }
        }

        // Faint dotted preview of today's random path when synced to world time
        if (controller.syncWorldTime && !controller.customMood) {
            for (int i = 0; i <= 28; i++) {
                float pxNorm = i / 28.0f;
                float pHalf = SkySpectrumController.funnelHalfHeight(pxNorm);
                float pMood = controller.sampleActivePathMood(pxNorm);
                float pyNorm = (0.5f - pHalf) + pMood * (2.0f * pHalf);
                int px = funX + (int) (pxNorm * (funW - 1));
                int py = funY + (int) (pyNorm * (funH - 1));
                context.fill(px, py, px + 2, py + 2, 0xAAFFFFFF);
            }
        }

        // White 2D Reticle Square positioned inside the funnel at (timeNorm, spectrumMood)
        float rxNorm = Math.max(0.0f, Math.min(1.0f, controller.timeNorm));
        float rHalf = SkySpectrumController.funnelHalfHeight(rxNorm);
        float ryNorm = (0.5f - rHalf) + controller.spectrumMood * (2.0f * rHalf);
        int cx = funX + (int) (rxNorm * (funW - 1));
        int cy = funY + (int) (ryNorm * (funH - 1));
        int r = 4;
        context.fill(cx - r, cy - r, cx + r + 1, cy - r + 1, 0xFFFFFFFF);
        context.fill(cx - r, cy + r, cx + r + 1, cy + r + 1, 0xFFFFFFFF);
        context.fill(cx - r, cy - r, cx - r + 1, cy + r + 1, 0xFFFFFFFF);
        context.fill(cx + r, cy - r, cx + r + 1, cy + r + 1, 0xFFFFFFFF);

        if ((controller.playCycle || controller.syncWorldTime) && timeSlider != null) {
            timeSlider.syncExternal(controller.timeNorm);
        }
        if (controller.syncWorldTime && !controller.customMood && moodSlider != null) {
            moodSlider.syncExternal(controller.spectrumMood);
        }
        if (lastUiPlay != controller.playCycle || lastUiSync != controller.syncWorldTime
                || lastUiStorm != controller.testStormFront || lastUiGenus != controller.cloudGenus) {
            syncToggleLabels();
        }

        super.render(context, mouseX, mouseY, delta);
    }

    public void flushConfigIfDirty() {
        if (configDirty) {
            configDirty = false;
            com.optim.shader.render.OptimConfig.saveFrom(controller, true);
        }
    }

    @Override
    public void removed() {
        flushConfigIfDirty();
        super.removed();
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

        public void syncExternal(double v) {
            this.value = Math.max(0.0, Math.min(1.0, v));
            updateMessage();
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