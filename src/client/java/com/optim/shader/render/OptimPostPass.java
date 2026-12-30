package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;

import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;

import net.minecraft.entity.LightningEntity;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;

import java.util.IdentityHashMap;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;



public class OptimPostPass {
    private static final int BLOOM_MIPS = 4;
    public static final int MAX_POINT_LIGHTS = 24;
    private static final int MAX_PLACED_LIGHTS = MAX_POINT_LIGHTS - 1;
    private static final int MAX_LAVA_LIGHTS = 9;
    private static final int MAX_TRACKED_LIGHTS = 32;

    public static int activePointLightCount = 0;
    public static int activeHandLightIdx = -1;
    public static final float[] activePointLightPos = new float[MAX_POINT_LIGHTS * 4];
    public static final float[] activePointLightCol = new float[MAX_POINT_LIGHTS * 4];
    public static final float[] activePointLightClearance = new float[MAX_POINT_LIGHTS];

    private final float[] cachedWorldPos = new float[MAX_POINT_LIGHTS * 4];
    private final float[] cachedCol      = new float[MAX_POINT_LIGHTS * 4];
    private final float[] candScore      = new float[MAX_POINT_LIGHTS];
    private final int[]   candKind       = new int[MAX_POINT_LIGHTS]; // 0=point, 1=clusterable, 2=lava
    private final boolean[] candHasHalo  = new boolean[MAX_POINT_LIGHTS];
    private final float[]   candClearance = new float[MAX_POINT_LIGHTS];
    private final boolean[] activeHasHalo = new boolean[MAX_POINT_LIGHTS];
    private final float[] trX = new float[MAX_TRACKED_LIGHTS];
    private final float[] trY = new float[MAX_TRACKED_LIGHTS];
    private final float[] trZ = new float[MAX_TRACKED_LIGHTS];
    private final float[] trRad = new float[MAX_TRACKED_LIGHTS];
    private final float[] trR = new float[MAX_TRACKED_LIGHTS];
    private final float[] trG = new float[MAX_TRACKED_LIGHTS];
    private final float[] trB = new float[MAX_TRACKED_LIGHTS];
    private final float[] trInten = new float[MAX_TRACKED_LIGHTS];
    private final float[] trClear = new float[MAX_TRACKED_LIGHTS];
    private final float[] trWeight = new float[MAX_TRACKED_LIGHTS];
    private final float[] trTarget = new float[MAX_TRACKED_LIGHTS];
    private final int[] trKind = new int[MAX_TRACKED_LIGHTS];
    private final boolean[] trHalo = new boolean[MAX_TRACKED_LIGHTS];
    private final boolean[] trClaimed = new boolean[MAX_TRACKED_LIGHTS];
    private final float[] trEmitPriority = new float[MAX_TRACKED_LIGHTS];
    private final int[] trEmitOrder = new int[MAX_TRACKED_LIGHTS];
    private long lastLightSmoothNanos = 0L;
    private final net.minecraft.util.math.BlockPos.Mutable tmpBlockPos = new net.minecraft.util.math.BlockPos.Mutable();
    private final float[] visViewPos     = new float[MAX_POINT_LIGHTS * 4];
    private final float[] visCol         = new float[MAX_POINT_LIGHTS * 4];
    private final float[] visScreen      = new float[MAX_POINT_LIGHTS * 4];
    private final float[] lightBoundsArr = new float[4];
    private int cachedLightCount = 0;
    private int cachedLavaCount = 0;
    private long lastLightScanNanos = 0L;
    private double lastScanX = 1e9, lastScanY = 1e9, lastScanZ = 1e9;
    private float lastScanYaw = 1e9f;
    private float lastScanPitch = 1e9f;
    private ClientWorld lastLightWorld = null;

    private SkyShaderProgram godrayShader;
    private SkyShaderProgram bloomDownShader;
    private SkyShaderProgram bloomUpShader;
    private SkyShaderProgram haloShader;
    private SkyShaderProgram compositeShader;

    private int sceneCopyFbo = 0;
    private int sceneColorTex = 0;
    private int sceneW = 0;
    private int sceneH = 0;

    private int godrayFbo = 0;
    private int godrayTex = 0;
    private int godrayBlurFbo = 0;
    private int godrayBlurTex = 0;
    private boolean hasPrevGodray = false;
    private float prevGodrayYaw = 0.0f;
    private float prevGodrayPitch = 0.0f;
    private double prevGodrayX = 0.0, prevGodrayY = 0.0, prevGodrayZ = 0.0;
    private ClientWorld lastGodrayWorld = null;
    private int haloFbo = 0;
    private int haloTex = 0;
    private int haloW = 0;
    private int haloH = 0;
    private int halfW = 0;
    private int halfH = 0;

    private final int[] bloomFbo = new int[BLOOM_MIPS];
    private final int[] bloomTex = new int[BLOOM_MIPS];
    private final int[] bloomW = new int[BLOOM_MIPS];
    private final int[] bloomH = new int[BLOOM_MIPS];

    private final Vector4f sunClip = new Vector4f();
    private final Vector4f tmpVec4 = new Vector4f();
    private final Vector4f tmpClip = new Vector4f();
    private int frameIndex = 0;

    private static final class LightSpec {
        final float r, g, b, radius, intensity, yOff, clearance;
        final int kind;
        final boolean hasHalo, isLava;
        LightSpec(float r, float g, float b, float radius, float intensity, float yOff, float clearance, int kind, boolean hasHalo, boolean isLava) {
            this.r = r; this.g = g; this.b = b; this.radius = radius; this.intensity = intensity;
            this.yOff = yOff; this.clearance = clearance; this.kind = kind; this.hasHalo = hasHalo; this.isLava = isLava;
        }
    }

    private static final class HandLightSpec {
        final float r, g, b, radius, intensity;
        HandLightSpec(float r, float g, float b, float radius, float intensity) {
            this.r = r; this.g = g; this.b = b; this.radius = radius; this.intensity = intensity;
        }
    }

    private static final LightSpec NO_LIGHT = new LightSpec(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0, false, false);
    private static final HandLightSpec NO_HAND_LIGHT = new HandLightSpec(0f, 0f, 0f, 0f, 0f);
    private static final IdentityHashMap<Block, LightSpec> BLOCK_LIGHT_CACHE = new IdentityHashMap<>(64);
    private static final IdentityHashMap<Item, HandLightSpec> ITEM_LIGHT_CACHE = new IdentityHashMap<>(32);

    private static LightSpec classifyBlock(Block block) {
        LightSpec spec = BLOCK_LIGHT_CACHE.get(block);
        if (spec != null) return spec;
        String path = Registries.BLOCK.getId(block).getPath();
        if (path.contains("end_portal") || path.contains("end_gateway") || path.contains("spawner")) {
            spec = NO_LIGHT;
        } else if (path.equals("lava_cauldron")) {
            spec = new LightSpec(1.00f, 0.38f, 0.06f, 6.2f, 0.82f, 0.72f, 0.96f, 1, false, false);
        } else if (path.contains("lava")) {
            spec = new LightSpec(1.00f, 0.36f, 0.06f, 7.6f, 0.88f, 0.50f, 0.96f, 2, false, true);
        } else if (path.contains("soul_")) {
            spec = new LightSpec(0.14f, 0.82f, 1.00f, 6.2f, 0.96f, path.contains("lantern") ? 0.42f : 0.58f, 0.62f, path.contains("fire") ? 1 : 0, true, false);
        } else if (path.equals("lantern")) {
            spec = new LightSpec(1.00f, 0.54f, 0.14f, 5.8f, 0.94f, 0.42f, 0.62f, 0, true, false);
        } else if (path.contains("torch") && !path.contains("redstone")) {
            spec = new LightSpec(1.00f, 0.56f, 0.16f, 5.4f, 0.84f, 0.62f, 0.62f, 0, true, false);
        } else if (path.contains("campfire") || path.equals("fire")) {
            spec = new LightSpec(1.00f, 0.44f, 0.09f, 6.6f, 0.96f, 0.48f, 0.62f, 1, true, false);
        } else if (path.equals("shroomlight")) {
            spec = new LightSpec(1.00f, 0.68f, 0.28f, 7.6f, 0.80f, 0.50f, 0.96f, 1, false, false);
        } else if (path.equals("glowstone")) {
            spec = new LightSpec(1.00f, 0.78f, 0.36f, 8.0f, 0.88f, 0.50f, 0.96f, 1, false, false);
        } else if (path.equals("crying_obsidian")) {
            spec = new LightSpec(0.62f, 0.18f, 1.00f, 5.4f, 0.86f, 0.50f, 0.96f, 1, false, false);
        } else if (path.equals("respawn_anchor")) {
            spec = new LightSpec(0.70f, 0.22f, 1.00f, 6.4f, 1.00f, 0.50f, 0.96f, 0, false, false);
        } else if (path.equals("sea_lantern") || path.equals("conduit") || path.equals("beacon")) {
            spec = new LightSpec(0.56f, 0.88f, 1.00f, 6.4f, 0.88f, 0.50f, 0.96f, 0, false, false);
        } else if (path.equals("verdant_froglight")) {
            spec = new LightSpec(0.42f, 1.00f, 0.56f, 6.4f, 0.92f, 0.50f, 0.96f, 0, false, false);
        } else if (path.equals("pearlescent_froglight")) {
            spec = new LightSpec(0.94f, 0.62f, 1.00f, 6.4f, 0.92f, 0.50f, 0.96f, 0, false, false);
        } else if (path.contains("froglight") || path.contains("lamp") || path.contains("jack_o_lantern")) {
            spec = new LightSpec(1.00f, 0.72f, 0.30f, 6.4f, 0.92f, 0.50f, 0.96f, 0, false, false);
        } else if (path.contains("candle")) {
            spec = new LightSpec(1.00f, 0.60f, 0.22f, 4.0f, 0.60f, 0.42f, 0.62f, 0, true, false);
        } else if (path.equals("end_rod")) {
            spec = new LightSpec(0.96f, 0.90f, 1.00f, 6.2f, 0.92f, 0.50f, 0.62f, 0, true, false);
        } else if (path.equals("nether_portal")) {
            spec = new LightSpec(0.64f, 0.20f, 1.00f, 6.8f, 0.98f, 0.50f, 0.92f, 1, false, false);
        } else if (path.contains("copper_bulb")) {
            spec = new LightSpec(1.00f, 0.62f, 0.22f, 6.4f, 0.92f, 0.50f, 0.96f, 0, false, false);
        } else if (path.contains("furnace") || path.equals("smoker")) {
            spec = new LightSpec(1.00f, 0.48f, 0.12f, 5.4f, 0.86f, 0.50f, 0.96f, 1, false, false);
        } else if (path.contains("cave_vines")) {
            spec = new LightSpec(1.00f, 0.78f, 0.34f, 4.6f, 0.68f, 0.50f, 0.62f, 0, true, false);
        } else if (path.equals("vault")) {
            spec = new LightSpec(1.00f, 0.58f, 0.24f, 5.2f, 0.78f, 0.50f, 0.96f, 0, false, false);
        } else {
            spec = NO_LIGHT;
        }
        BLOCK_LIGHT_CACHE.put(block, spec);
        return spec;
    }

    private static HandLightSpec classifyHandItem(Item item) {
        HandLightSpec spec = ITEM_LIGHT_CACHE.get(item);
        if (spec != null) return spec;
        String p = Registries.ITEM.getId(item).getPath();
        if (p.contains("lantern") || p.contains("torch") || p.contains("campfire") || p.contains("glowstone")
            || p.contains("shroomlight") || p.contains("froglight") || p.equals("end_rod") || p.equals("blaze_rod")
            || p.equals("lava_bucket")) {
            if (p.contains("soul_")) {
                spec = new HandLightSpec(0.16f, 0.82f, 1.00f, 6.6f, 0.88f);
            } else if (p.equals("sea_lantern")) {
                spec = new HandLightSpec(0.58f, 0.90f, 1.00f, 7.0f, 0.82f);
            } else if (p.equals("end_rod")) {
                spec = new HandLightSpec(0.94f, 0.88f, 1.00f, 6.2f, 0.78f);
            } else if (p.equals("verdant_froglight")) {
                spec = new HandLightSpec(0.42f, 1.00f, 0.56f, 6.8f, 0.86f);
            } else if (p.equals("pearlescent_froglight")) {
                spec = new HandLightSpec(0.94f, 0.62f, 1.00f, 6.8f, 0.86f);
            } else if (p.equals("lava_bucket")) {
                spec = new HandLightSpec(1.00f, 0.38f, 0.06f, 7.6f, 0.96f);
            } else {
                spec = new HandLightSpec(1.00f, 0.56f, 0.16f, 7.2f, 0.92f);
            }
        } else {
            spec = NO_HAND_LIGHT;
        }
        ITEM_LIGHT_CACHE.put(item, spec);
        return spec;
    }

    public void ensureInit() {
        if (godrayShader == null) {
            godrayShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/fullscreen_quad.vsh",
                "/assets/optimshader/shaders/optim_godrays.fsh"
            );
            bloomDownShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/fullscreen_quad.vsh",
                "/assets/optimshader/shaders/optim_bloom_down.fsh"
            );
            bloomUpShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/fullscreen_quad.vsh",
                "/assets/optimshader/shaders/optim_bloom_up.fsh"
            );
            haloShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/fullscreen_quad.vsh",
                "/assets/optimshader/shaders/optim_lantern_halo.fsh"
            );
            compositeShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/fullscreen_quad.vsh",
                "/assets/optimshader/shaders/optim_post_composite.fsh"
            );
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private boolean isOpenAirNeighbor(ClientWorld world, ChunkSection sec, int lx, int ly, int lz, int wx, int wy, int wz) {
        BlockState st = (lx >= 0 && lx < 16 && ly >= 0 && ly < 16 && lz >= 0 && lz < 16)
            ? sec.getBlockState(lx, ly, lz)
            : world.getBlockState(tmpBlockPos.set(wx, wy, wz));
        return !st.isOpaque() && st.getFluidState().isEmpty();
    }

    private boolean isFluidNeighbor(ClientWorld world, ChunkSection sec, int lx, int ly, int lz, int wx, int wy, int wz) {
        if (lx >= 0 && lx < 16 && ly >= 0 && ly < 16 && lz >= 0 && lz < 16) {
            return !sec.getBlockState(lx, ly, lz).getFluidState().isEmpty();
        }
        return !world.getBlockState(tmpBlockPos.set(wx, wy, wz)).getFluidState().isEmpty();
    }

    private boolean isOpaqueNeighbor(ClientWorld world, ChunkSection sec, int lx, int ly, int lz, int wx, int wy, int wz) {
        if (lx >= 0 && lx < 16 && ly >= 0 && ly < 16 && lz >= 0 && lz < 16) {
            return sec.getBlockState(lx, ly, lz).isOpaque();
        }
        return world.getBlockState(tmpBlockPos.set(wx, wy, wz)).isOpaque();
    }

    private boolean isBlockBuried(ClientWorld world, ChunkSection sec, int lx, int ly, int lz, int wx, int wy, int wz) {
        return isOpaqueNeighbor(world, sec, lx + 1, ly, lz, wx + 1, wy, wz)
            && isOpaqueNeighbor(world, sec, lx - 1, ly, lz, wx - 1, wy, wz)
            && isOpaqueNeighbor(world, sec, lx, ly + 1, lz, wx, wy + 1, wz)
            && isOpaqueNeighbor(world, sec, lx, ly - 1, lz, wx, wy - 1, wz)
            && isOpaqueNeighbor(world, sec, lx, ly, lz + 1, wx, wy, wz + 1)
            && isOpaqueNeighbor(world, sec, lx, ly, lz - 1, wx, wy, wz - 1);
    }

    public void updateLights(ClientWorld world, Camera camera, java.util.List<LightningEntity> lightningEntities, java.util.List<EndCrystalEntity> endCrystals) {
        if (world == null || camera == null) {
            activePointLightCount = 0;
            activeHandLightIdx = -1;
            cachedLightCount = 0;
            cachedLavaCount = 0;
            return;
        }
        Vec3d cam = camera.getPos();
        float yaw = camera.getYaw();
        float pitch = camera.getPitch();
        double dx = cam.x - lastScanX, dy = cam.y - lastScanY, dz = cam.z - lastScanZ;
        float dyaw = Math.abs(yaw - lastScanYaw);
        if (dyaw > 180.0f) dyaw = 360.0f - dyaw;
        float dpitch = Math.abs(pitch - lastScanPitch);
        long nowScanN = System.nanoTime();
        MinecraftClient mcScan = MinecraftClient.getInstance();
        boolean scanPaused = (mcScan != null && mcScan.isPaused());
        long scanElapsed = nowScanN - lastLightScanNanos;
        boolean movedOrTurned = (dx * dx + dy * dy + dz * dz > 6.25) || (dyaw > 22.0f) || (dpitch > 22.0f);
        boolean needRescan = (world != lastLightWorld)
            || (lastLightScanNanos == 0L)
            || (!scanPaused && scanElapsed >= 250_000_000L)
            || (!scanPaused && movedOrTurned && scanElapsed >= 180_000_000L);

        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(camera.getPitch());
        float fx = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float fy = (float) (-Math.sin(pitchRad));
        float fz = (float) (Math.cos(yawRad) * Math.cos(pitchRad));

        boolean isNetherNow = (world.getRegistryKey() == World.NETHER);
        boolean isEndNow    = (world.getRegistryKey() == World.END);
        float activeMaxDist = (isNetherNow || isEndNow) ? 54.0f : 36.0f;
        if (world != lastLightWorld) {
            for (int t = 0; t < MAX_TRACKED_LIGHTS; t++) { trWeight[t] = 0.0f; trTarget[t] = 0.0f; }
        }
        if (needRescan) {
            lastLightWorld = world;
            lastScanX = cam.x;
            lastScanY = cam.y;
            lastScanZ = cam.z;
            lastScanYaw = yaw;
            lastScanPitch = pitch;
            lastLightScanNanos = nowScanN;
            cachedLightCount = 0;
            cachedLavaCount = 0;

            boolean isNether = (world.getRegistryKey() == World.NETHER);
            boolean isEnd    = (world.getRegistryKey() == World.END);
            int chunkRad = (isNether || isEnd) ? 3 : 2;
            int secRadY  = (isNether || isEnd) ? 3 : 2;
            float maxDist = (isNether || isEnd) ? 54.0f : 36.0f;
            float maxDist2 = maxDist * maxDist;

            int camCX = ((int) Math.floor(cam.x)) >> 4;
            int camCZ = ((int) Math.floor(cam.z)) >> 4;
            int bottomSec = world.getBottomSectionCoord();
            int camSecY = ((int) Math.floor(cam.y)) >> 4;

            for (int cz = camCZ - chunkRad; cz <= camCZ + chunkRad; cz++) {
                for (int cx = camCX - chunkRad; cx <= camCX + chunkRad; cx++) {
                    WorldChunk chunk = world.getChunkManager().getWorldChunk(cx, cz);
                    if (chunk == null) continue;
                    ChunkSection[] sections = chunk.getSectionArray();
                    int baseX = cx << 4;
                    int baseZ = cz << 4;

                    for (int sIdx = 0; sIdx < sections.length; sIdx++) {
                        int secY = bottomSec + sIdx;
                        if (Math.abs(secY - camSecY) > secRadY) continue;
                        ChunkSection sec = sections[sIdx];
                        if (sec == null || sec.isEmpty()) continue;
                        if (!sec.hasAny(st -> {
                            int lum = st.getLuminance();
                            return lum >= 10 || (lum >= 3 && (st.isIn(net.minecraft.registry.tag.BlockTags.CANDLES) || st.isIn(net.minecraft.registry.tag.BlockTags.CANDLE_CAKES)));
                        })) continue;

                        int baseY = secY << 4;
                        for (int ly = 0; ly < 16; ly++) {
                            float wy = baseY + ly;
                            float ddy = (wy + 0.5f) - (float) cam.y;
                            if (ddy * ddy > maxDist2) continue;
                            for (int lz = 0; lz < 16; lz++) {
                                float wz = baseZ + lz + 0.5f;
                                float ddz = wz - (float) cam.z;
                                float dyz2 = ddy * ddy + ddz * ddz;
                                if (dyz2 > maxDist2) continue;
                                for (int lx = 0; lx < 16; lx++) {
                                    BlockState st = sec.getBlockState(lx, ly, lz);
                                    int lum = st.getLuminance();
                                    boolean isLitCandle = (lum >= 3 && lum < 12 && (st.isIn(net.minecraft.registry.tag.BlockTags.CANDLES) || st.isIn(net.minecraft.registry.tag.BlockTags.CANDLE_CAKES)));
                                    if (lum < 10 && !isLitCandle) continue;

                                    float wx = baseX + lx + 0.5f;
                                    float ddx = wx - (float) cam.x;
                                    float dist2 = ddx * ddx + dyz2;
                                    if (dist2 > maxDist2) continue;

                                    LightSpec spec = classifyBlock(st.getBlock());
                                    if (spec == NO_LIGHT) continue;

                                    // Skip completely buried blocks so hidden shroomlights/lava never bleed through walls
                                    if (isBlockBuried(world, sec, lx, ly, lz, baseX + lx, baseY + ly, baseZ + lz)) continue;

                                    float yOff = spec.yOff;
                                    float r = spec.r, g = spec.g, b = spec.b;
                                    float radius = spec.radius, intensity = spec.intensity;
                                    if (isLitCandle) {
                                        float frac = lum / 12.0f;
                                        radius *= (0.72f + 0.28f * frac);
                                        intensity *= (0.45f + 0.55f * frac);
                                    }
                                    float clearance = spec.clearance;
                                    int kind = spec.kind;
                                    boolean hasHalo = spec.hasHalo;

                                    if (spec.isLava) {
                                        int ibx = baseX + lx;
                                        int iby = baseY + ly;
                                        int ibz = baseZ + lz;
                                        boolean nLava = isFluidNeighbor(world, sec, lx, ly, lz - 1, ibx, iby, ibz - 1);
                                        boolean sLava = isFluidNeighbor(world, sec, lx, ly, lz + 1, ibx, iby, ibz + 1);
                                        boolean eLava = isFluidNeighbor(world, sec, lx + 1, ly, lz, ibx + 1, iby, ibz);
                                        boolean wLava = isFluidNeighbor(world, sec, lx - 1, ly, lz, ibx - 1, iby, ibz);
                                        if (nLava && sLava && eLava && wLava) continue;
                                        boolean touchesAir = isOpenAirNeighbor(world, sec, lx, ly + 1, lz, ibx, iby + 1, ibz)
                                            || isOpenAirNeighbor(world, sec, lx + 1, ly, lz, ibx + 1, iby, ibz)
                                            || isOpenAirNeighbor(world, sec, lx - 1, ly, lz, ibx - 1, iby, ibz)
                                            || isOpenAirNeighbor(world, sec, lx, ly, lz + 1, ibx, iby, ibz + 1)
                                            || isOpenAirNeighbor(world, sec, lx, ly, lz - 1, ibx, iby, ibz - 1);
                                        if (!touchesAir) continue;

                                        boolean aboveLava = isFluidNeighbor(world, sec, lx, ly + 1, lz, ibx, iby + 1, ibz);
                                        boolean belowLava = isFluidNeighbor(world, sec, lx, ly - 1, lz, ibx, iby - 1, ibz);
                                        boolean isLavaFall = aboveLava || (belowLava && !nLava && !sLava && !eLava && !wLava);
                                        if (isLavaFall) kind = 3;
                                        yOff = isLavaFall ? 0.50f : 1.32f;
                                        radius = isLavaFall ? 10.6f : 9.0f;
                                        intensity = isLavaFall ? 1.26f : 1.06f;
                                    }
                                    float invD = (dist2 > 1e-4f) ? (1.0f / (float) Math.sqrt(dist2)) : 1.0f;
                                    float fwdDot = (ddx * fx + ddy * fy + ddz * fz) * invD;
                                    float ft = Math.max(0.0f, Math.min(1.0f, (fwdDot + 0.45f) * 0.69f));
                                    float smoothCone = 1.85f - 1.25f * ft * ft * (3.0f - 2.0f * ft);
                                    float nearLock = Math.max(0.0f, Math.min(1.0f, (dist2 - 64.0f) / 220.0f));
                                    float viewWeight = 1.0f + (smoothCone - 1.0f) * nearLock;
                                    float score = dist2 * viewWeight + ((kind == 2) ? 24.0f : 0.0f);
                                    if (kind == 3) score *= 0.45f;
                                    if (hasHalo) score *= 0.25f;

                                    insertLight(wx, wy + yOff, wz, radius, r, g, b, intensity, score, kind, hasHalo, clearance);
                                }
                            }
                        }
                    }
                }
            }
        }

        long nowN = System.nanoTime();
        MinecraftClient mcPause = MinecraftClient.getInstance();
        boolean paused = (mcPause != null && mcPause.isPaused());
        float dt = (paused || lastLightSmoothNanos == 0L) ? (paused ? 0.0f : 0.016f) : Math.min((nowN - lastLightSmoothNanos) * 1e-9f, 0.06f);
        lastLightSmoothNanos = nowN;

        for (int t = 0; t < MAX_TRACKED_LIGHTS; t++) {
            trTarget[t] = 0.0f;
            trClaimed[t] = false;
        }
        float posBlend = 1.0f - (float) Math.exp(-dt * 5.5f);
        for (int i = 0; i < cachedLightCount; i++) {
            int o = i * 4;
            float wx = cachedWorldPos[o], wy = cachedWorldPos[o + 1], wz = cachedWorldPos[o + 2];
            float ddx = wx - (float) cam.x, ddy = wy - (float) cam.y, ddz = wz - (float) cam.z;
            float dist = (float) Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz);
            float rangeFade = 1.0f - smoothstep(activeMaxDist * 0.65f, activeMaxDist, dist);
            if (rangeFade <= 0.005f) continue;

            int kind = candKind[i];
            float matchR2 = (kind == 2) ? 16.0f : ((kind == 3) ? 10.24f : ((kind == 1) ? 8.0f : 0.75f));
            int bestT = -1;
            float bestD2 = matchR2;
            for (int t = 0; t < MAX_TRACKED_LIGHTS; t++) {
                if (trClaimed[t] || trWeight[t] <= 0.001f || trKind[t] != kind) continue;
                float ex = trX[t] - wx, ey = trY[t] - wy, ez = trZ[t] - wz;
                float e2 = ex * ex + ey * ey + ez * ez;
                if (e2 < bestD2) { bestD2 = e2; bestT = t; }
            }
            if (bestT >= 0) {
                trClaimed[bestT] = true;
                trX[bestT] += (wx - trX[bestT]) * posBlend;
                trY[bestT] += (wy - trY[bestT]) * posBlend;
                trZ[bestT] += (wz - trZ[bestT]) * posBlend;
                trRad[bestT] = cachedWorldPos[o + 3];
                trR[bestT] = cachedCol[o]; trG[bestT] = cachedCol[o + 1]; trB[bestT] = cachedCol[o + 2];
                trInten[bestT] = cachedCol[o + 3];
                trClear[bestT] = candClearance[i];
                trHalo[bestT] = candHasHalo[i];
                trTarget[bestT] = rangeFade;
            } else {
                int slot = -1;
                float minW = 2.0f;
                for (int t = 0; t < MAX_TRACKED_LIGHTS; t++) {
                    if (trClaimed[t]) continue;
                    if (trWeight[t] < minW) { minW = trWeight[t]; slot = t; if (minW <= 0.001f) break; }
                }
                if (slot >= 0) {
                    trClaimed[slot] = true;
                    trX[slot] = wx; trY[slot] = wy; trZ[slot] = wz;
                    trRad[slot] = cachedWorldPos[o + 3];
                    trR[slot] = cachedCol[o]; trG[slot] = cachedCol[o + 1]; trB[slot] = cachedCol[o + 2];
                    trInten[slot] = cachedCol[o + 3];
                    trClear[slot] = candClearance[i];
                    trHalo[slot] = candHasHalo[i];
                    trKind[slot] = kind;
                    trWeight[slot] = Math.min((kind == 0 && dist < 10.0f) ? 0.35f : 0.05f, rangeFade);
                    trTarget[slot] = rangeFade;
                }
            }
        }
        int emitCount = 0;
        for (int t = 0; t < MAX_TRACKED_LIGHTS; t++) {
            float rx = trX[t] - (float) cam.x, ry = trY[t] - (float) cam.y, rz = trZ[t] - (float) cam.z;
            float d2 = rx * rx + ry * ry + rz * rz;
            float inRate = (trKind[t] == 0 && d2 < 121.0f) ? 10.5f : 3.4f;
            float rate = (trTarget[t] > trWeight[t]) ? inRate : 2.6f;
            trWeight[t] += (trTarget[t] - trWeight[t]) * (1.0f - (float) Math.exp(-dt * rate));
            if (trTarget[t] <= 0.001f && trWeight[t] < 0.004f) trWeight[t] = 0.0f;
            if (trWeight[t] > 0.004f) {
                trEmitPriority[emitCount] = trWeight[t] / (1.0f + d2 * 0.015f);
                trEmitOrder[emitCount] = t;
                emitCount++;
            }
        }
        if (emitCount > 2) {
            int sortLimit = Math.min(emitCount - 1, MAX_PLACED_LIGHTS);
            for (int a = 0; a < sortLimit; a++) {
                int best = a;
                for (int b = a + 1; b < emitCount; b++) {
                    if (trEmitPriority[b] > trEmitPriority[best]) best = b;
                }
                if (best != a) {
                    float tp = trEmitPriority[a]; trEmitPriority[a] = trEmitPriority[best]; trEmitPriority[best] = tp;
                    int ti = trEmitOrder[a]; trEmitOrder[a] = trEmitOrder[best]; trEmitOrder[best] = ti;
                }
            }
            if (emitCount > MAX_PLACED_LIGHTS) emitCount = MAX_PLACED_LIGHTS;
        }

        activePointLightCount = emitCount;
        activeHandLightIdx = -1;
        for (int i = 0; i < emitCount; i++) {
            int t = trEmitOrder[i];
            int o = i * 4;
            activePointLightPos[o]     = trX[t] - (float) cam.x;
            activePointLightPos[o + 1] = trY[t] - (float) cam.y;
            activePointLightPos[o + 2] = trZ[t] - (float) cam.z;
            activePointLightPos[o + 3] = trRad[t];
            activePointLightCol[o]     = trR[t];
            activePointLightCol[o + 1] = trG[t];
            activePointLightCol[o + 2] = trB[t];
            activePointLightCol[o + 3] = trInten[t] * trWeight[t];
            activePointLightClearance[i] = trClear[t];
            activeHasHalo[i]             = trHalo[t];
        }

        int crystalLightsAdded = 0;
        int boltSlot = -1;
        if (lightningEntities != null) {
            for (int i = 0; i < lightningEntities.size(); i++) {
                Vec3d lp = lightningEntities.get(i).getPos();
                double ldx = lp.x - cam.x, ldz = lp.z - cam.z;
                if (ldx * ldx + ldz * ldz < 96.0 * 96.0) {
                    int slot = (activePointLightCount < MAX_POINT_LIGHTS)
                        ? activePointLightCount++
                        : (MAX_POINT_LIGHTS - 1);
                    int o = slot * 4;
                    activePointLightPos[o]     = (float) ldx;
                    activePointLightPos[o + 1] = (float) (lp.y + 6.0 - cam.y);
                    activePointLightPos[o + 2] = (float) ldz;
                    activePointLightPos[o + 3] = 42.0f;
                    activePointLightCol[o]     = 0.72f;
                    activePointLightCol[o + 1] = 0.88f;
                    activePointLightCol[o + 2] = 1.00f;
                    activePointLightCol[o + 3] = 3.20f;
                    activePointLightClearance[slot] = 0.50f;
                    activeHasHalo[slot]             = true;
                    boltSlot = slot;
                    break;
                }
            }
        }
        if (isEndNow && endCrystals != null) {
            for (int i = 0; i < endCrystals.size() && crystalLightsAdded < 6; i++) {
                Vec3d cp = endCrystals.get(i).getPos();
                double cdx = cp.x - cam.x, cdy = cp.y + 1.2 - cam.y, cdz = cp.z - cam.z;
                if (cdx * cdx + cdy * cdy + cdz * cdz < 56.0 * 56.0) {
                    int slot = (activePointLightCount < MAX_PLACED_LIGHTS)
                        ? activePointLightCount++
                        : Math.max(0, MAX_PLACED_LIGHTS - 1 - crystalLightsAdded);
                    int o = slot * 4;
                    activePointLightPos[o]     = (float) cdx;
                    activePointLightPos[o + 1] = (float) cdy;
                    activePointLightPos[o + 2] = (float) cdz;
                    activePointLightPos[o + 3] = 11.0f;
                    activePointLightCol[o]     = 0.96f;
                    activePointLightCol[o + 1] = 0.42f;
                    activePointLightCol[o + 2] = 1.00f;
                    activePointLightCol[o + 3] = 1.15f;
                    activePointLightClearance[slot] = 0.65f;
                    activeHasHalo[slot]             = true;
                    crystalLightsAdded++;
                }
            }
        }

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            net.minecraft.item.ItemStack mainSt = mc.player.getMainHandStack();
            net.minecraft.item.ItemStack offSt  = mc.player.getOffHandStack();
            HandLightSpec hSpec = NO_HAND_LIGHT;
            boolean isMain = true;
            if (!mainSt.isEmpty()) {
                hSpec = classifyHandItem(mainSt.getItem());
            }
            if (hSpec == NO_HAND_LIGHT && !offSt.isEmpty()) {
                hSpec = classifyHandItem(offSt.getItem());
                isMain = false;
            }
            if (hSpec != NO_HAND_LIGHT) {
                float rx = (float) Math.cos(yawRad);
                float rz = (float) Math.sin(yawRad);
                float side = isMain ? 0.26f : -0.26f;

                int slot = (activePointLightCount < MAX_POINT_LIGHTS)
                    ? activePointLightCount++
                    : ((boltSlot == MAX_POINT_LIGHTS - 1) ? (MAX_POINT_LIGHTS - 2) : (MAX_POINT_LIGHTS - 1));
                int o = slot * 4;
                activePointLightPos[o]     = fx * 0.24f + rx * side;
                activePointLightPos[o + 1] = -0.18f + fy * 0.16f;
                activePointLightPos[o + 2] = fz * 0.24f + rz * side;
                activePointLightPos[o + 3] = hSpec.radius;
                activePointLightCol[o]     = hSpec.r;
                activePointLightCol[o + 1] = hSpec.g;
                activePointLightCol[o + 2] = hSpec.b;
                activePointLightCol[o + 3] = hSpec.intensity;
                activePointLightClearance[slot] = 0.42f;
                activeHasHalo[slot]             = false;
                activeHandLightIdx = slot;
            }
        }
    }

    private void insertLight(float wx, float wy, float wz, float rad, float r, float g, float b, float inten, float score, int kind, boolean hasHalo, float clearance) {
        float minSep2 = (kind == 2) ? 16.0f : ((kind == 3) ? 9.0f : ((kind == 1) ? 7.84f : 0.0f));
        if (minSep2 > 0.0f) {
            for (int i = 0; i < cachedLightCount; i++) {
                if (candKind[i] != kind) continue;
                int o = i * 4;
                float ex = cachedWorldPos[o] - wx;
                float ey = cachedWorldPos[o + 1] - wy;
                float ez = cachedWorldPos[o + 2] - wz;
                if (ex * ex + ey * ey + ez * ez < minSep2) {
                    if (score < candScore[i] * 0.65f) {
                        candScore[i] = score;
                        candHasHalo[i] = hasHalo;
                        candClearance[i] = clearance;
                        cachedWorldPos[o]     = wx;
                        cachedWorldPos[o + 1] = wy;
                        cachedWorldPos[o + 2] = wz;
                        cachedWorldPos[o + 3] = rad;
                        cachedCol[o]          = r;
                        cachedCol[o + 1]      = g;
                        cachedCol[o + 2]      = b;
                        cachedCol[o + 3]      = inten;
                    }
                    return;
                }
            }
        }

        boolean isLava = (kind == 2 || kind == 3);
        int slot;
        if (isLava && cachedLavaCount >= MAX_LAVA_LIGHTS) {
            int worstLava = -1;
            float worstScore = -1.0f;
            for (int i = 0; i < cachedLightCount; i++) {
                if ((candKind[i] == 2 || candKind[i] == 3) && candScore[i] > worstScore) {
                    worstScore = candScore[i];
                    worstLava = i;
                }
            }
            if (worstLava < 0 || score >= worstScore) return;
            slot = worstLava;
        } else if (cachedLightCount < MAX_PLACED_LIGHTS) {
            slot = cachedLightCount++;
            if (isLava) cachedLavaCount++;
        } else {
            int worst = 0;
            float worstScore = candScore[0];
            for (int i = 1; i < MAX_PLACED_LIGHTS; i++) {
                if (candScore[i] > worstScore) {
                    worstScore = candScore[i];
                    worst = i;
                }
            }
            if (score >= worstScore) return;
            boolean worstIsLava = (candKind[worst] == 2 || candKind[worst] == 3);
            if (worstIsLava && !isLava) cachedLavaCount--;
            else if (!worstIsLava && isLava) cachedLavaCount++;
            slot = worst;
        }

        candScore[slot] = score;
        candKind[slot] = kind;
        candHasHalo[slot] = hasHalo;
        candClearance[slot] = clearance;
        int o = slot * 4;
        cachedWorldPos[o]     = wx;
        cachedWorldPos[o + 1] = wy;
        cachedWorldPos[o + 2] = wz;
        cachedWorldPos[o + 3] = rad;
        cachedCol[o]          = r;
        cachedCol[o + 1]      = g;
        cachedCol[o + 2]      = b;
        cachedCol[o + 3]      = inten;
    }


    private boolean ensureBuffers(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        if (fullW < 16 || fullH < 16) return false;
        if (sceneCopyFbo != 0 && sceneW == fullW && sceneH == fullH) return true;

        if (sceneColorTex != 0) { GL11.glDeleteTextures(sceneColorTex); sceneColorTex = 0; }
        if (sceneCopyFbo != 0)  { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (godrayTex != 0) { GL11.glDeleteTextures(godrayTex); godrayTex = 0; }
        if (godrayFbo != 0) { GL30.glDeleteFramebuffers(godrayFbo); godrayFbo = 0; }
        if (godrayBlurTex != 0) { GL11.glDeleteTextures(godrayBlurTex); godrayBlurTex = 0; }
        if (godrayBlurFbo != 0) { GL30.glDeleteFramebuffers(godrayBlurFbo); godrayBlurFbo = 0; }
        if (haloTex != 0) { GL11.glDeleteTextures(haloTex); haloTex = 0; }
        if (haloFbo != 0) { GL30.glDeleteFramebuffers(haloFbo); haloFbo = 0; }
        for (int i = 0; i < BLOOM_MIPS; i++) {
            if (bloomTex[i] != 0) { GL11.glDeleteTextures(bloomTex[i]); bloomTex[i] = 0; }
            if (bloomFbo[i] != 0) { GL30.glDeleteFramebuffers(bloomFbo[i]); bloomFbo[i] = 0; }
        }

        hasPrevGodray = false;
        sceneW = fullW;
        sceneH = fullH;
        haloW = Math.max(32, fullW / 2);
        haloH = Math.max(32, fullH / 2);
        halfW = Math.max(16, fullW / 4);
        halfH = Math.max(16, fullH / 4);

        sceneColorTex = GlUtils.createTex2D(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, sceneW, sceneH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        sceneCopyFbo  = GlUtils.createColorFbo(sceneColorTex);

        int hdrIntFmt = GL30.GL_R11F_G11F_B10F;
        int hdrFmt    = GL11.GL_RGB;
        int hdrType   = GL11.GL_FLOAT;
        godrayTex = GlUtils.createTex2D(hdrIntFmt, hdrFmt, hdrType, halfW, halfH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        godrayFbo = GlUtils.createColorFbo(godrayTex);
        if (godrayFbo == 0) {
            GL11.glDeleteTextures(godrayTex);
            hdrIntFmt = GL30.GL_RGBA16F;
            hdrFmt    = GL11.GL_RGBA;
            hdrType   = GL30.GL_HALF_FLOAT;
            godrayTex = GlUtils.createTex2D(hdrIntFmt, hdrFmt, hdrType, halfW, halfH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
            godrayFbo = GlUtils.createColorFbo(godrayTex);
        }
        godrayBlurTex = GlUtils.createTex2D(hdrIntFmt, hdrFmt, hdrType, halfW, halfH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        godrayBlurFbo = GlUtils.createColorFbo(godrayBlurTex);
        haloTex = GlUtils.createTex2D(hdrIntFmt, hdrFmt, hdrType, haloW, haloH, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
        haloFbo = GlUtils.createColorFbo(haloTex);
        int mw = halfW;
        int mh = halfH;
        boolean ok = (sceneCopyFbo != 0 && godrayFbo != 0 && godrayBlurFbo != 0 && haloFbo != 0);
        for (int i = 0; i < BLOOM_MIPS; i++) {
            bloomW[i] = mw;
            bloomH[i] = mh;
            bloomTex[i] = GlUtils.createTex2D(hdrIntFmt, hdrFmt, hdrType, mw, mh, GL11.GL_LINEAR, GL12.GL_CLAMP_TO_EDGE);
            bloomFbo[i] = GlUtils.createColorFbo(bloomTex[i]);
            if (bloomFbo[i] == 0) ok = false;
            mw = Math.max(4, mw / 2);
            mh = Math.max(4, mh / 2);
        }

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        if (!ok) {
            if (sceneColorTex != 0) { GL11.glDeleteTextures(sceneColorTex); sceneColorTex = 0; }
            if (sceneCopyFbo != 0)  { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
            if (godrayTex != 0)     { GL11.glDeleteTextures(godrayTex); godrayTex = 0; }
            if (godrayFbo != 0)     { GL30.glDeleteFramebuffers(godrayFbo); godrayFbo = 0; }
            if (godrayBlurTex != 0) { GL11.glDeleteTextures(godrayBlurTex); godrayBlurTex = 0; }
            if (godrayBlurFbo != 0) { GL30.glDeleteFramebuffers(godrayBlurFbo); godrayBlurFbo = 0; }
            if (haloTex != 0)       { GL11.glDeleteTextures(haloTex); haloTex = 0; }
            if (haloFbo != 0)       { GL30.glDeleteFramebuffers(haloFbo); haloFbo = 0; }
            for (int i = 0; i < BLOOM_MIPS; i++) {
                if (bloomTex[i] != 0) { GL11.glDeleteTextures(bloomTex[i]); bloomTex[i] = 0; }
                if (bloomFbo[i] != 0) { GL30.glDeleteFramebuffers(bloomFbo[i]); bloomFbo[i] = 0; }
            }
            sceneW = 0; sceneH = 0;
        }
        return ok;
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - e0) / (e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    }

    public void renderPostPass(FrameContext fc, CloudUniforms uniforms, int standaloneDepthTex) {
        Camera camera = fc.camera;
        Matrix4f projMat = fc.projMat;
        Matrix4f viewMat = fc.viewMat;
        boolean isNether = fc.isNether;
        boolean isEnd = fc.isEnd;

        if (godrayShader == null || camera == null) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        Framebuffer mcFbo = mc.getFramebuffer();
        if (mcFbo == null) return;

        int fullW = (fc.viewport[2] >= 16) ? fc.viewport[2] : mcFbo.textureWidth;
        int fullH = (fc.viewport[3] >= 16) ? fc.viewport[3] : mcFbo.textureHeight;
        int offscreenDepthTex = (standaloneDepthTex > 0) ? standaloneDepthTex : mcFbo.getDepthAttachment();
        if (fullW < 16 || fullH < 16 || offscreenDepthTex <= 0) {
            GpuPassProfiler.endFrame();
            return;
        }

        if (!ensureBuffers(fullW, fullH, fc.prevDrawFbo, fc.prevReadFbo)) {
            GpuPassProfiler.endFrame();
            return;
        }

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fc.prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneCopyFbo);
        GpuPassProfiler.begin(GpuPassProfiler.Pass.BLITS);
        GL30.glBlitFramebuffer(
            fc.viewport[0], fc.viewport[1], fc.viewport[0] + fullW, fc.viewport[1] + fullH,
            0, 0, fullW, fullH,
            GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST
        );
        GpuPassProfiler.end();

        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        boolean submerged = (camera.getSubmersionType() != CameraSubmersionType.NONE);
        float rainAmt = (isNether || isEnd) ? 0.0f : Math.max(uniforms.rainMorph, uniforms.stormDarken * 0.65f);
        sunClip.set(uniforms.sunDir.x * 1000.0f, uniforms.sunDir.y * 1000.0f, uniforms.sunDir.z * 1000.0f, 1.0f);
        fc.viewProjNoTrans.transform(sunClip);

        float sunU = 0.5f, sunV = 0.5f, sunVis = 0.0f;
        if (!isNether && !isEnd && !submerged && sunClip.w > 0.05f && uniforms.crepuscularRays > 0.01f && uniforms.nightFactor < 0.94f && Math.max(uniforms.stormDarken, uniforms.rainMorph) < 0.85f) {
            sunU = (sunClip.x / sunClip.w) * 0.5f + 0.5f;
            sunV = (sunClip.y / sunClip.w) * 0.5f + 0.5f;
            float offX = Math.max(0.0f, Math.max(-sunU, sunU - 1.0f));
            float offY = Math.max(0.0f, Math.max(-sunV, sunV - 1.0f));
            float offDist = (float) Math.hypot(offX, offY);
            float elevVis = smoothstep(-0.025f, 0.045f, uniforms.sunDir.y);
            sunVis = smoothstep(0.88f, 0.08f, offDist) * elevVis;
        }

        if (fc.world != lastGodrayWorld) {
            lastGodrayWorld = fc.world;
            hasPrevGodray = false;
        }
        float godrayStrength = 0.0f;
        if (sunVis > 0.005f) {
            float curYaw = camera.getYaw();
            float curPitch = camera.getPitch();
            Vec3d camP = camera.getPos();
            float dyaw = Math.abs(curYaw - prevGodrayYaw);
            if (dyaw > 180.0f) dyaw = 360.0f - dyaw;
            float rotDelta = dyaw + Math.abs(curPitch - prevGodrayPitch);
            double mdx = camP.x - prevGodrayX, mdy = camP.y - prevGodrayY, mdz = camP.z - prevGodrayZ;
            float moveDelta = (float) Math.sqrt(mdx * mdx + mdy * mdy + mdz * mdz);
            float tBlend = hasPrevGodray ? Math.max(0.28f, Math.min(0.95f, 0.28f + rotDelta * 0.14f + moveDelta * 1.4f)) : 1.0f;

            GpuPassProfiler.begin(GpuPassProfiler.Pass.POST_GODRAYS);
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, godrayFbo);
            GL11.glViewport(0, 0, halfW, halfH);
            godrayShader.bind();
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneColorTex);
            godrayShader.setUniform1i("uSceneColorTex", 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, offscreenDepthTex);
            godrayShader.setUniform1i("uSceneDepthTex", 1);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasPrevGodray ? godrayBlurTex : GlUtils.getDummyTex2D());
            godrayShader.setUniform1i("uPrevGodrayTex", 2);
            godrayShader.setUniform1f("uTemporalBlend", tBlend);
            godrayShader.setUniform3f("uSunScreenUV", sunU, sunV, sunVis);
            org.joml.Vector3f sLin = uniforms.getSunLin();
            godrayShader.setUniform3f("uSunLin", sLin.x, sLin.y, sLin.z);
            godrayShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
            godrayShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
            godrayShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            godrayShader.setUniform1f("uRainMorph", uniforms.rainMorph);
            godrayShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            godrayShader.setUniform1f("uAspect", (float) fullW / Math.max(1.0f, (float) fullH));
            godrayShader.setUniform1i("uFrameIndex", frameIndex);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            godrayShader.unbind();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, godrayBlurFbo);
            GL11.glViewport(0, 0, halfW, halfH);
            bloomUpShader.bind();
            bloomUpShader.setUniform1f("uFilterRadius", 1.15f);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, godrayTex);
            bloomUpShader.setUniform1i("uSrcTex", 0);
            bloomUpShader.setUniform2f("uSrcTexel", 1.0f / halfW, 1.0f / halfH);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            bloomUpShader.unbind();
            GpuPassProfiler.end();
            hasPrevGodray = true;
            prevGodrayYaw = curYaw;
            prevGodrayPitch = curPitch;
            prevGodrayX = camP.x;
            prevGodrayY = camP.y;
            prevGodrayZ = camP.z;
            godrayStrength = uniforms.crepuscularRays * (0.38f + 0.46f * uniforms.sunsetFactor) * (1.0f - uniforms.stratusMist * 0.78f);
        } else {
            hasPrevGodray = false;
        }

        GpuPassProfiler.begin(GpuPassProfiler.Pass.POST_BLOOM);
        bloomDownShader.bind();
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, offscreenDepthTex);
        bloomDownShader.setUniform1i("uSceneDepthTex", 1);
        bloomDownShader.setUniform1f("uNightFactor", uniforms.nightFactor);
        bloomDownShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
        bloomDownShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
        bloomDownShader.setUniform1f("uRainMorph", rainAmt);
        bloomDownShader.setUniform1i("uIsNether", isNether ? 1 : 0);
        bloomDownShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);

        int srcTex = sceneColorTex;
        int srcW = fullW;
        int srcH = fullH;
        for (int i = 0; i < BLOOM_MIPS; i++) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, bloomFbo[i]);
            GL11.glViewport(0, 0, bloomW[i], bloomH[i]);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcTex);
            bloomDownShader.setUniform1i("uSrcTex", 0);
            bloomDownShader.setUniform2f("uSrcTexel", 1.0f / srcW, 1.0f / srcH);
            bloomDownShader.setUniform1i("uIsFirstPass", (i == 0) ? 1 : 0);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            srcTex = bloomTex[i];
            srcW = bloomW[i];
            srcH = bloomH[i];
        }
        bloomDownShader.unbind();

        RenderSystem.enableBlend();
        RenderSystem.blendFunc(GlStateManager.SrcFactor.ONE, GlStateManager.DstFactor.ONE);
        bloomUpShader.bind();
        bloomUpShader.setUniform1f("uFilterRadius", isNether ? 1.56f : (isEnd ? 1.48f : 1.25f));
        for (int i = BLOOM_MIPS - 1; i > 0; i--) {
            int dst = i - 1;
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, bloomFbo[dst]);
            GL11.glViewport(0, 0, bloomW[dst], bloomH[dst]);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, bloomTex[i]);
            bloomUpShader.setUniform1i("uSrcTex", 0);
            bloomUpShader.setUniform2f("uSrcTexel", 1.0f / bloomW[i], 1.0f / bloomH[i]);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }
        bloomUpShader.unbind();
        GpuPassProfiler.end();
        RenderSystem.disableBlend();

        int visCount = 0;
        float minU = 1.0f, minV = 1.0f, maxU = 0.0f, maxV = 0.0f;
        if (!submerged && activePointLightCount > 0 && standaloneDepthTex > 0) {
            float p00 = (float) Math.sqrt(projMat.m00() * projMat.m00() + projMat.m10() * projMat.m10() + projMat.m20() * projMat.m20()) * 0.5f;
            float p11 = (float) Math.sqrt(projMat.m01() * projMat.m01() + projMat.m11() * projMat.m11() + projMat.m21() * projMat.m21()) * 0.5f;
            for (int i = 0; i < activePointLightCount; i++) {
                if (i == activeHandLightIdx || !activeHasHalo[i]) continue;
                int o = i * 4;
                float rad = activePointLightPos[o + 3];
                float haloRad = (rad > 16.0f) ? Math.min(rad * 0.35f, 9.0f) : Math.min(rad * 0.52f, 2.85f);
                tmpVec4.set(activePointLightPos[o], activePointLightPos[o + 1], activePointLightPos[o + 2], 1.0f);
                viewMat.transform(tmpVec4);
                float vx = tmpVec4.x, vy = tmpVec4.y, vz = tmpVec4.z;
                if (vz - haloRad > -0.05f) continue;

                float scrU = -2.0f, scrV = -2.0f, scrZ = -vz;
                float lMinU, lMinV, lMaxU, lMaxV;
                if (vz + haloRad > -0.25f) {
                    lMinU = 0.0f; lMinV = 0.0f; lMaxU = 1.0f; lMaxV = 1.0f;
                    if (vz < -0.15f) {
                        tmpClip.set(vx, vy, vz, 1.0f);
                        projMat.transform(tmpClip);
                        if (tmpClip.w > 0.05f) {
                            scrU = (tmpClip.x / tmpClip.w) * 0.5f + 0.5f;
                            scrV = (tmpClip.y / tmpClip.w) * 0.5f + 0.5f;
                            scrZ = tmpClip.w;
                        }
                    }
                } else {
                    tmpClip.set(vx, vy, vz, 1.0f);
                    projMat.transform(tmpClip);
                    scrU = (tmpClip.x / tmpClip.w) * 0.5f + 0.5f;
                    scrV = (tmpClip.y / tmpClip.w) * 0.5f + 0.5f;
                    scrZ = tmpClip.w;
                    float nearZ = Math.max(-vz - haloRad, 0.25f);
                    float stretchX = 1.0f + Math.min(Math.abs(scrU - 0.5f) * 2.0f, 1.5f) * 0.45f;
                    float stretchY = 1.0f + Math.min(Math.abs(scrV - 0.5f) * 2.0f, 1.5f) * 0.45f;
                    float du = (haloRad * p00 * stretchX) / nearZ + 0.04f;
                    float dv = (haloRad * p11 * stretchY) / nearZ + 0.04f;
                    lMinU = scrU - du; lMaxU = scrU + du;
                    lMinV = scrV - dv; lMaxV = scrV + dv;
                    if (lMaxU < 0.0f || lMinU > 1.0f || lMaxV < 0.0f || lMinV > 1.0f) continue;
                }
                if (lMinU < minU) minU = lMinU;
                if (lMinV < minV) minV = lMinV;
                if (lMaxU > maxU) maxU = lMaxU;
                if (lMaxV > maxV) maxV = lMaxV;

                int d = visCount * 4;
                visViewPos[d]     = vx;
                visViewPos[d + 1] = vy;
                visViewPos[d + 2] = vz;
                visViewPos[d + 3] = rad;
                visCol[d]         = activePointLightCol[o];
                visCol[d + 1]     = activePointLightCol[o + 1];
                visCol[d + 2]     = activePointLightCol[o + 2];
                visCol[d + 3]     = activePointLightCol[o + 3];
                visScreen[d]      = scrU;
                visScreen[d + 1]  = scrV;
                visScreen[d + 2]  = scrZ;
                visScreen[d + 3]  = 0.0f;
                visCount++;
            }
            lightBoundsArr[0] = Math.max(0.0f, minU);
            lightBoundsArr[1] = Math.max(0.0f, minV);
            lightBoundsArr[2] = Math.min(1.0f, maxU);
            lightBoundsArr[3] = Math.min(1.0f, maxV);
        }

        boolean hasStandaloneDepth = (standaloneDepthTex > 0);
        boolean hasHaloTex = false;
        if (visCount > 0 && hasStandaloneDepth && haloFbo != 0
                && lightBoundsArr[2] > lightBoundsArr[0] && lightBoundsArr[3] > lightBoundsArr[1]) {
            GpuPassProfiler.begin(GpuPassProfiler.Pass.POST_HALO);
            try {
            int hPad = 4;
            int hSx0 = Math.max(0, (int) Math.floor(lightBoundsArr[0] * haloW) - hPad);
            int hSy0 = Math.max(0, (int) Math.floor(lightBoundsArr[1] * haloH) - hPad);
            int hSx1 = Math.min(haloW, (int) Math.ceil(lightBoundsArr[2] * haloW) + hPad);
            int hSy1 = Math.min(haloH, (int) Math.ceil(lightBoundsArr[3] * haloH) + hPad);
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(hSx0, hSy0, Math.max(1, hSx1 - hSx0), Math.max(1, hSy1 - hSy0));
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, haloFbo);
            GL11.glViewport(0, 0, haloW, haloH);
            haloShader.bind();
            GL13.glActiveTexture(GL13.GL_TEXTURE3);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, standaloneDepthTex);
            haloShader.setUniform1i("uSceneDepthTex", 3);
            haloShader.setUniformMatrix4f("uInvProj", fc.invProj);
            haloShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
            haloShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
            haloShader.setUniform2f("uHalfInvRes", 1.0f / haloW, 1.0f / haloH);
            haloShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            haloShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
            haloShader.setUniform1f("uRainMorph", rainAmt);
            haloShader.setUniform1f("uHazeDensity", uniforms.hazeDensity);
            haloShader.setUniform1i("uIsNether", isNether ? 1 : 0);
            haloShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
            haloShader.setUniform1i("uPointLightCount", visCount);
            haloShader.setUniform4fv("uLightBounds", lightBoundsArr);
            haloShader.setUniform4fv("uPointLightViewPos", visViewPos);
            haloShader.setUniform4fv("uPointLightCol", visCol);
            haloShader.setUniform4fv("uPointLightScreen", visScreen);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            haloShader.unbind();
            hasHaloTex = true;
            } finally {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GpuPassProfiler.end();
            }
        }

        fc.restoreFboAndViewport();

        int dummy2D = GlUtils.getDummyTex2D();
        compositeShader.bind();
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneColorTex);
        compositeShader.setUniform1i("uSceneColorTex", 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, bloomTex[0]);
        compositeShader.setUniform1i("uBloomTex", 1);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, godrayBlurTex);
        compositeShader.setUniform1i("uGodrayTex", 2);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasStandaloneDepth ? standaloneDepthTex : dummy2D);
        compositeShader.setUniform1i("uSceneDepthTex", 3);
        compositeShader.setUniform1i("uHasSceneDepth", hasStandaloneDepth ? 1 : 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, hasHaloTex ? haloTex : dummy2D);
        compositeShader.setUniform1i("uHaloTex", 4);
        compositeShader.setUniform1i("uHasHaloTex", hasHaloTex ? 1 : 0);
        if (hasHaloTex) {
            compositeShader.setUniform4fv("uLightBounds", lightBoundsArr);
        }

        compositeShader.setUniformMatrix4f("uInvProj", fc.invProj);
        compositeShader.setUniform2f("uDepthLin", fc.depthLinA, fc.depthLinB);
        compositeShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
        float bloomAmt = submerged ? 0.14f : (isNether ? 0.56f : (isEnd ? 0.46f : (0.24f + 0.14f * Math.max(uniforms.sunsetFactor, uniforms.nightFactor))));
        float sharpAmt = submerged ? 0.0f : (isNether ? 0.04f : (isEnd ? 0.14f : (0.26f * (1.0f - 0.85f * rainAmt))));
        compositeShader.setUniform1f("uBloomStrength", bloomAmt);
        compositeShader.setUniform1f("uGodrayStrength", godrayStrength);
        compositeShader.setUniform1f("uSharpenStrength", sharpAmt);
        compositeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
        compositeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);
        compositeShader.setUniform1f("uTime", fc.elapsedSec);
        if (isNether) {
            compositeShader.setUniformMatrix4f("uInvViewMat", fc.invView);
            compositeShader.setUniform3f("uCamPos", fc.camX, fc.camY, fc.camZ);
        }
        float lFlash = (!isNether && !isEnd && !submerged) ? uniforms.lightningFlash : 0.0f;
        compositeShader.setUniform1f("uLightningFlash", lFlash);
        compositeShader.setUniform1f("uLightningBoltVis", (!isNether && !isEnd && !submerged) ? uniforms.lightningBoltVis : 0.0f);
        compositeShader.setUniform1f("uLightningSeed", uniforms.lightningSeed);
        if (lFlash > 0.005f) {
            tmpVec4.set(uniforms.lightningDir.x, uniforms.lightningDir.y, uniforms.lightningDir.z, 0.0f);
            viewMat.transform(tmpVec4);
            compositeShader.setUniform3f("uLightningViewDir", tmpVec4.x, tmpVec4.y, tmpVec4.z);
        }

        GpuPassProfiler.begin(GpuPassProfiler.Pass.POST_COMP);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        GpuPassProfiler.end();
        compositeShader.unbind();

        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        if (!mc.isPaused()) frameIndex = (frameIndex + 1) & 1023;
        GpuPassProfiler.endFrame();
    }

    public void destroy() {
        if (godrayShader != null) { godrayShader.destroy(); godrayShader = null; }
        if (bloomDownShader != null) { bloomDownShader.destroy(); bloomDownShader = null; }
        if (bloomUpShader != null) { bloomUpShader.destroy(); bloomUpShader = null; }
        if (haloShader != null) { haloShader.destroy(); haloShader = null; }
        if (compositeShader != null) { compositeShader.destroy(); compositeShader = null; }
        if (sceneColorTex != 0) { GL11.glDeleteTextures(sceneColorTex); sceneColorTex = 0; }
        if (sceneCopyFbo != 0)  { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (godrayTex != 0)     { GL11.glDeleteTextures(godrayTex); godrayTex = 0; }
        if (godrayFbo != 0)     { GL30.glDeleteFramebuffers(godrayFbo); godrayFbo = 0; }
        if (godrayBlurTex != 0) { GL11.glDeleteTextures(godrayBlurTex); godrayBlurTex = 0; }
        if (godrayBlurFbo != 0) { GL30.glDeleteFramebuffers(godrayBlurFbo); godrayBlurFbo = 0; }
        if (haloTex != 0)       { GL11.glDeleteTextures(haloTex); haloTex = 0; }
        if (haloFbo != 0)       { GL30.glDeleteFramebuffers(haloFbo); haloFbo = 0; }
        GpuPassProfiler.destroy();
        for (int i = 0; i < BLOOM_MIPS; i++) {
            if (bloomTex[i] != 0) { GL11.glDeleteTextures(bloomTex[i]); bloomTex[i] = 0; }
            if (bloomFbo[i] != 0) { GL30.glDeleteFramebuffers(bloomFbo[i]); bloomFbo[i] = 0; }
        }
    }
}