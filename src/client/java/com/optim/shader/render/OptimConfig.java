package com.optim.shader.render;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Persists user-facing quality settings to config/optimshader.json and picks
 * sensible GPU-tier defaults on first launch (or when switching GPUs before customizing).
 */
public final class OptimConfig {
    public enum GpuTier { LOW, MEDIUM, HIGH }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "optimshader.json";

    private static final Pattern NV_RTX_ALL   = Pattern.compile("\\brtx\\s*([2-9]\\d{3}|a[2-6]000|pro\\s*[2-6]000|\\d{4}\\s*ada)");
    private static final Pattern NV_RTX_ENTRY = Pattern.compile("\\brtx\\s*([2-5]050|1000\\s*ada)\\b");
    private static final Pattern NV_GTX_HIGH  = Pattern.compile("\\bgtx\\s*(1070|1080|1660)");
    private static final Pattern NV_GTX_MED   = Pattern.compile("\\bgtx\\s*(1050|1060|1650|970|980|780)");
    private static final Pattern NV_LOW       = Pattern.compile("\\b(gt\\s*\\d{3,4}|mx\\s*[1-5]\\d{2}|nvs\\s*\\d+|quadro\\s*[km]|quadro\\s*p(400|600|620|1000))\\b");
    private static final Pattern AMD_RX_HIGH  = Pattern.compile("\\brx\\s*(9\\d{3}|7[6-9]\\d{2}|6[6-9]\\d{2}|5[6-7]\\d{2}|vega\\s*(56|64|frontier|vii))\\b");
    private static final Pattern AMD_RX_MED   = Pattern.compile("\\brx\\s*(75\\d{2}|6[4-5]\\d{2}|5[3-5]\\d{2}|5[6-9]0|4[7-8]0)\\b");
    private static final Pattern AMD_IGPU_MED = Pattern.compile("\\b(890m|880m|860m|840m|8060s|8050s|8040s|780m|760m|740m|680m|660m|vangogh|rembrandt|phoenix|strix)\\b");
    private static final Pattern INT_ARC_HIGH = Pattern.compile("\\barc\\b.*\\b(a770|a750|b580|b570|pro\\s*b60)\\b");
    private static final Pattern APPLE_HIGH   = Pattern.compile("\\bapple\\s*m\\d+.*\\b(pro|max|ultra)\\b");
    private static final Pattern APPLE_MED    = Pattern.compile("\\bapple\\s*m\\d+\\b");

    private static boolean initialized = false;
    private static String lastRenderer = "Unknown";
    private static GpuTier lastTier = GpuTier.MEDIUM;
    private static boolean userCustomized = false;

    private OptimConfig() {}

    private static Path getConfigPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
    }

    private static String queryGpuString() {
        if (!RenderSystem.isOnRenderThread()) return "";
        try {
            if (GL.getCapabilities() == null) return "";
            String renderer = GL11.glGetString(GL11.GL_RENDERER);
            String vendor = GL11.glGetString(GL11.GL_VENDOR);
            String r = (renderer != null) ? renderer.trim() : "";
            String v = (vendor != null) ? vendor.trim() : "";
            if (!r.isEmpty() && !v.isEmpty() && !r.toLowerCase(Locale.ROOT).contains(v.toLowerCase(Locale.ROOT))) {
                return v + " | " + r;
            }
            return !r.isEmpty() ? r : v;
        } catch (Throwable t) {
            return "";
        }
    }

    public static GpuTier classifyGpu(String gpuString) {
        if (gpuString == null || gpuString.isBlank()) return GpuTier.MEDIUM;
        String s = gpuString.toLowerCase(Locale.ROOT);

        if (s.contains("llvmpipe") || s.contains("swiftshader") || s.contains("softpipe")
                || s.contains("lavapipe") || s.contains("microsoft basic") || s.contains("gdi generic")
                || s.contains("vmware") || s.contains("virtualbox") || s.contains("paravirt")) {
            return GpuTier.LOW;
        }

        if (s.contains("nvidia") || s.contains("geforce") || s.contains("quadro")) {
            if (NV_RTX_ALL.matcher(s).find()) {
                return NV_RTX_ENTRY.matcher(s).find() ? GpuTier.MEDIUM : GpuTier.HIGH;
            }
            if (NV_GTX_HIGH.matcher(s).find()) return GpuTier.HIGH;
            if (NV_GTX_MED.matcher(s).find())  return GpuTier.MEDIUM;
            if (s.contains("gtx"))             return GpuTier.LOW;
            if (NV_LOW.matcher(s).find())      return GpuTier.LOW;
            return GpuTier.MEDIUM;
        }

        if (s.contains("amd") || s.contains("radeon") || s.contains("ati technologies")) {
            if (AMD_RX_HIGH.matcher(s).find() || s.contains("radeon pro w") || s.contains("radeon pro v")) {
                return GpuTier.HIGH;
            }
            if (AMD_RX_MED.matcher(s).find() || AMD_IGPU_MED.matcher(s).find()) {
                return GpuTier.MEDIUM;
            }
            if (s.contains("vega") || s.contains("radeon(tm) graphics") || s.contains("renoir")
                    || s.contains("cezanne") || s.contains("barcelo") || s.contains("picasso")
                    || s.contains("raven") || s.contains("raphael") || s.contains("rx 550")
                    || s.contains("rx 540") || s.contains("radeon r")) {
                return GpuTier.LOW;
            }
            return GpuTier.MEDIUM;
        }

        if (s.contains("intel")) {
            if (INT_ARC_HIGH.matcher(s).find()) return GpuTier.HIGH;
            if (s.contains("arc") || s.contains("iris xe") || s.contains("iris(r) xe")
                    || s.contains("meteor lake") || s.contains("lunar lake") || s.contains("panther lake")
                    || s.contains("alchemist") || s.contains("battlemage")) {
                return GpuTier.MEDIUM;
            }
            return GpuTier.LOW;
        }

        if (s.contains("apple")) {
            if (APPLE_HIGH.matcher(s).find()) return GpuTier.HIGH;
            if (APPLE_MED.matcher(s).find())  return GpuTier.MEDIUM;
            return GpuTier.LOW;
        }

        return GpuTier.MEDIUM;
    }

    private static void applyTierDefaults(SkySpectrumController c, GpuTier tier) {
        switch (tier) {
            case LOW -> {
                c.waterMode = 1;       // Fast (no SSR)
                c.terrainFxMode = 1;   // Cloud Only
                c.giMode = 0;          // OFF
                c.cloudResPreset = 0;  // 50%
                c.crepuscularRays = 0.45f;
            }
            case HIGH -> {
                c.waterMode = 0;       // SSR
                c.terrainFxMode = 0;   // All
                c.giMode = 1;          // SSGI ON
                c.cloudResPreset = 1;  // 75%
                c.crepuscularRays = 0.72f;
            }
            default -> {
                c.waterMode = 0;       // SSR
                c.terrainFxMode = 0;   // All
                c.giMode = 1;          // SSGI ON
                c.cloudResPreset = 0;  // 50%
                c.crepuscularRays = 0.72f;
            }
        }
        c.savedCrepuscularRays = c.crepuscularRays;
        c.spectrumRevision++;
    }

    private static int clampInt(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    private static int getInt(JsonObject o, String k, int def) {
        JsonElement e = o.get(k);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) ? e.getAsInt() : def;
    }

    private static float getFloat(JsonObject o, String k, float def) {
        JsonElement e = o.get(k);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) ? e.getAsFloat() : def;
    }

    private static boolean getBool(JsonObject o, String k, boolean def) {
        JsonElement e = o.get(k);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean()) ? e.getAsBoolean() : def;
    }

    private static String getStr(JsonObject o, String k, String def) {
        JsonElement e = o.get(k);
        return (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) ? e.getAsString() : def;
    }

    public static void initIfNeeded(SkySpectrumController controller) {
        if (initialized || controller == null) return;
        String gpu = queryGpuString();
        if (gpu.isEmpty()) return;
        initialized = true;
        lastRenderer = gpu;
        lastTier = classifyGpu(gpu);

        Path path = getConfigPath();
        if (Files.isRegularFile(path)) {
            try {
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                JsonElement el = JsonParser.parseString(raw);
                if (el != null && el.isJsonObject()) {
                    JsonObject obj = el.getAsJsonObject();
                    userCustomized = getBool(obj, "userCustomized", true);
                    String savedGpu = getStr(obj, "detectedGpu", "");
                    String savedTier = getStr(obj, "detectedTier", "");
                    boolean gpuChanged = !savedGpu.isEmpty() && !savedGpu.equals(gpu);
                    boolean tierChanged = !savedTier.isEmpty() && !savedTier.equals(lastTier.name());
                    if (!userCustomized && (gpuChanged || tierChanged)) {
                        applyTierDefaults(controller, lastTier);
                        saveFrom(controller, false);
                        System.out.println("[OptimShader] Re-applied " + lastTier + " defaults (" + gpu
                            + ", prevGpu=" + savedGpu + ", prevTier=" + savedTier + ") to config/" + FILE_NAME);
                        return;
                    }
                    applyTierDefaults(controller, lastTier);
                    controller.waterMode       = clampInt(getInt(obj, "waterMode", controller.waterMode), 0, 2);
                    controller.terrainFxMode   = clampInt(getInt(obj, "terrainFxMode", controller.terrainFxMode), 0, 2);
                    controller.giMode          = clampInt(getInt(obj, "giMode", controller.giMode), 0, 1);
                    controller.cloudResPreset  = clampInt(getInt(obj, "cloudResPreset", controller.cloudResPreset), 0, 2);
                    float loadedRays           = Math.max(0.0f, Math.min(1.0f, getFloat(obj, "crepuscularRays", controller.savedCrepuscularRays)));
                    controller.crepuscularRays = loadedRays;
                    controller.savedCrepuscularRays = loadedRays;
                    controller.spectrumRevision++;
                    System.out.println("[OptimShader] Loaded config/" + FILE_NAME
                        + " (gpu=" + gpu + ", tier=" + lastTier
                        + ", W=" + controller.waterMode + ", FX=" + controller.terrainFxMode
                        + ", GI=" + controller.giMode + ", Res=" + controller.getCloudResLabel() + ")");
                    return;
                }
            } catch (Exception e) {
                System.err.println("[OptimShader] Failed reading config/" + FILE_NAME + ", re-detecting: " + e.getMessage());
            }
        }

        applyTierDefaults(controller, lastTier);
        saveFrom(controller, false);
        System.out.println("[OptimShader] First-run GPU detect: " + lastTier + " (" + gpu
            + ") -> saved config/" + FILE_NAME);
    }

    public static void saveFrom(SkySpectrumController c, boolean markCustomized) {
        if (c == null) return;
        if (markCustomized) userCustomized = true;
        JsonObject obj = new JsonObject();
        obj.addProperty("detectedGpu", lastRenderer);
        obj.addProperty("detectedTier", lastTier.name());
        obj.addProperty("userCustomized", userCustomized);
        obj.addProperty("waterMode", c.waterMode);
        obj.addProperty("terrainFxMode", c.terrainFxMode);
        obj.addProperty("giMode", c.giMode);
        obj.addProperty("cloudResPreset", c.cloudResPreset);
        obj.addProperty("crepuscularRays", Math.round(c.savedCrepuscularRays * 1000.0f) / 1000.0f);
        try {
            Path path = getConfigPath();
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
        } catch (Exception e) {
            System.err.println("[OptimShader] Failed saving config/" + FILE_NAME + ": " + e.getMessage());
        }
    }

    public static void enforceGraphicsCompatibility(net.minecraft.client.MinecraftClient client, SkySpectrumController spectrum, boolean notify) {
        if (client == null || client.options == null || client.worldRenderer == null || spectrum == null) return;
        if (spectrum.waterMode == 2) return;
        var opt = client.options.getGraphicsMode();
        if (opt.getValue() == net.minecraft.client.option.GraphicsMode.FABULOUS) {
            opt.setValue(net.minecraft.client.option.GraphicsMode.FANCY);
            client.options.write();
            System.out.println("[OptimShader] Switched Minecraft Graphics from Fabulous! to Fancy so custom water stays enabled.");
            if (notify && client.player != null) {
                client.player.sendMessage(net.minecraft.text.Text.literal("Optim Shader: Switched Graphics to Fancy for custom water"), true);
            }
        }
    }
}