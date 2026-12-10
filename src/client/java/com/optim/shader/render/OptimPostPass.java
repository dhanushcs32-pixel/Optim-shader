package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.CameraSubmersionType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

public class OptimPostPass {
    private static final int BLOOM_MIPS = 5;
    public static final int MAX_POINT_LIGHTS = 24;
    private static final int MAX_PLACED_LIGHTS = MAX_POINT_LIGHTS - 1;
    private static final int MAX_LAVA_LIGHTS = 8;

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
    private final net.minecraft.util.math.BlockPos.Mutable tmpBlockPos = new net.minecraft.util.math.BlockPos.Mutable();
    private final float[] visViewPos     = new float[MAX_POINT_LIGHTS * 4];
    private final float[] visCol         = new float[MAX_POINT_LIGHTS * 4];
    private final float[] visScreen      = new float[MAX_POINT_LIGHTS * 4];
    private final float[] lightBoundsArr = new float[4];
    private int cachedLightCount = 0;
    private int cachedLavaCount = 0;
    private int lightScanCooldown = 0;
    private double lastScanX = 1e9, lastScanY = 1e9, lastScanZ = 1e9;
    private float lastScanYaw = 1e9f;
    private ClientWorld lastLightWorld = null;

    private SkyShaderProgram godrayShader;
    private SkyShaderProgram bloomDownShader;
    private SkyShaderProgram bloomUpShader;
    private SkyShaderProgram compositeShader;

    private int sceneCopyFbo = 0;
    private int sceneColorTex = 0;
    private int sceneW = 0;
    private int sceneH = 0;

    private int godrayFbo = 0;
    private int godrayTex = 0;
    private int halfW = 0;
    private int halfH = 0;

    private final int[] bloomFbo = new int[BLOOM_MIPS];
    private final int[] bloomTex = new int[BLOOM_MIPS];
    private final int[] bloomW = new int[BLOOM_MIPS];
    private final int[] bloomH = new int[BLOOM_MIPS];

    private final Matrix4f viewNoTrans = new Matrix4f();
    private final Matrix4f viewProjNoTrans = new Matrix4f();
    private final Matrix4f invProj = new Matrix4f();
    private final Vector4f sunClip = new Vector4f();
    private final Vector4f tmpVec4 = new Vector4f();
    private final Vector4f tmpClip = new Vector4f();
    private final int[] prevViewport = new int[4];
    private final int[] savedTex2D = new int[4];
    private int frameIndex = 0;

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

    private static boolean isSectionBlockBuried(ChunkSection sec, int lx, int ly, int lz) {
        if (lx <= 0 || lx >= 15 || ly <= 0 || ly >= 15 || lz <= 0 || lz >= 15) return false;
        return sec.getBlockState(lx + 1, ly, lz).isOpaque()
            && sec.getBlockState(lx - 1, ly, lz).isOpaque()
            && sec.getBlockState(lx, ly + 1, lz).isOpaque()
            && sec.getBlockState(lx, ly - 1, lz).isOpaque()
            && sec.getBlockState(lx, ly, lz + 1).isOpaque()
            && sec.getBlockState(lx, ly, lz - 1).isOpaque();
    }

    public void updateLights(ClientWorld world, Camera camera) {
        if (world == null || camera == null) {
            activePointLightCount = 0;
            activeHandLightIdx = -1;
            cachedLightCount = 0;
            cachedLavaCount = 0;
            return;
        }
        Vec3d cam = camera.getPos();
        float yaw = camera.getYaw();
        double dx = cam.x - lastScanX, dy = cam.y - lastScanY, dz = cam.z - lastScanZ;
        float dyaw = Math.abs(yaw - lastScanYaw);
        if (dyaw > 180.0f) dyaw = 360.0f - dyaw;
        boolean needRescan = (world != lastLightWorld)
            || (--lightScanCooldown <= 0)
            || (dx * dx + dy * dy + dz * dz > 2.25)
            || (dyaw > 18.0f);

        double yawRad = Math.toRadians(yaw);
        double pitchRad = Math.toRadians(camera.getPitch());
        float fx = (float) (-Math.sin(yawRad) * Math.cos(pitchRad));
        float fy = (float) (-Math.sin(pitchRad));
        float fz = (float) (Math.cos(yawRad) * Math.cos(pitchRad));

        if (needRescan) {
            lastLightWorld = world;
            lastScanX = cam.x;
            lastScanY = cam.y;
            lastScanZ = cam.z;
            lastScanYaw = yaw;
            lightScanCooldown = 8;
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
                        if (!sec.hasAny(st -> st.getLuminance() >= 10)) continue;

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
                                    if (st.getLuminance() < 10) continue;

                                    float wx = baseX + lx + 0.5f;
                                    float ddx = wx - (float) cam.x;
                                    float dist2 = ddx * ddx + dyz2;
                                    if (dist2 > maxDist2) continue;

                                    String path = Registries.BLOCK.getId(st.getBlock()).getPath();
                                    if (path.contains("end_portal") || path.contains("end_gateway") || path.contains("spawner")) {
                                        continue;
                                    }

                                    // Skip completely buried blocks so hidden shroomlights/lava never bleed through walls
                                    if (isSectionBlockBuried(sec, lx, ly, lz)) continue;

                                    float yOff = 0.50f;
                                    float r, g, b, radius, intensity;
                                    float clearance = 0.40f;
                                    int kind = 0; // 0 = distinct point, 1 = clusterable vein, 2 = lava fall/shore
                                    boolean hasHalo = false;

                                    if (path.contains("lava")) {
                                        int ibx = baseX + lx;
                                        int iby = baseY + ly;
                                        int ibz = baseZ + lz;
                                        boolean nLava = isFluidNeighbor(world, sec, lx, ly, lz - 1, ibx, iby, ibz - 1);
                                        boolean sLava = isFluidNeighbor(world, sec, lx, ly, lz + 1, ibx, iby, ibz + 1);
                                        boolean eLava = isFluidNeighbor(world, sec, lx + 1, ly, lz, ibx + 1, iby, ibz);
                                        boolean wLava = isFluidNeighbor(world, sec, lx - 1, ly, lz, ibx - 1, iby, ibz);
                                        // Skip ALL interior lava-ocean tiles (both Y=31 surface and submerged Y<=30!)
                                        if (nLava && sLava && eLava && wLava) continue;
                                        // Skip submerged lava blocks with zero open air neighbors
                                        boolean touchesAir = isOpenAirNeighbor(world, sec, lx, ly + 1, lz, ibx, iby + 1, ibz)
                                            || isOpenAirNeighbor(world, sec, lx + 1, ly, lz, ibx + 1, iby, ibz)
                                            || isOpenAirNeighbor(world, sec, lx - 1, ly, lz, ibx - 1, iby, ibz)
                                            || isOpenAirNeighbor(world, sec, lx, ly, lz + 1, ibx, iby, ibz + 1)
                                            || isOpenAirNeighbor(world, sec, lx, ly, lz - 1, ibx, iby, ibz - 1);
                                        if (!touchesAir) continue;

                                        boolean aboveLava = isFluidNeighbor(world, sec, lx, ly + 1, lz, ibx, iby + 1, ibz);
                                        boolean belowLava = isFluidNeighbor(world, sec, lx, ly - 1, lz, ibx, iby - 1, ibz);
                                        boolean isLavaFall = aboveLava || (belowLava && !nLava && !sLava && !eLava && !wLava);
                                        yOff = isLavaFall ? 0.50f : 1.32f;
                                        r = 1.00f; g = 0.36f; b = 0.06f;
                                        radius = isLavaFall ? 8.6f : 7.6f;
                                        intensity = isLavaFall ? 1.05f : 0.88f;
                                        clearance = 0.96f;
                                        kind = 2;
                                    } else if (path.contains("soul_")) {
                                        r = 0.14f; g = 0.82f; b = 1.00f;
                                        yOff = path.contains("lantern") ? 0.34f : 0.58f;
                                        radius = 6.2f; intensity = 0.96f;
                                        kind = path.contains("fire") ? 1 : 0;
                                        hasHalo = true;
                                    } else if (path.equals("lantern")) {
                                        r = 1.00f; g = 0.54f; b = 0.14f;
                                        yOff = 0.34f;
                                        radius = 5.8f; intensity = 0.94f;
                                        hasHalo = true;
                                    } else if (path.contains("torch") && !path.contains("redstone")) {
                                        r = 1.00f; g = 0.56f; b = 0.16f;
                                        yOff = 0.62f;
                                        radius = 5.4f; intensity = 0.84f;
                                        hasHalo = true;
                                    } else if (path.contains("campfire") || path.equals("fire")) {
                                        r = 1.00f; g = 0.44f; b = 0.09f;
                                        yOff = 0.48f;
                                        radius = 6.6f; intensity = 0.96f;
                                        kind = 1;
                                        hasHalo = true;
                                    } else if (path.equals("shroomlight")) {
                                        r = 1.00f; g = 0.64f; b = 0.20f;
                                        radius = 8.0f; intensity = 1.15f;
                                        clearance = 0.96f;
                                        kind = 1;
                                    } else if (path.equals("glowstone")) {
                                        r = 1.00f; g = 0.74f; b = 0.26f;
                                        radius = 8.2f; intensity = 1.18f;
                                        clearance = 0.96f;
                                        kind = 1;
                                    } else if (path.equals("crying_obsidian")) {
                                        r = 0.62f; g = 0.18f; b = 1.00f;
                                        radius = 5.4f; intensity = 0.86f;
                                        clearance = 0.96f;
                                        kind = 1;
                                    } else if (path.equals("respawn_anchor")) {
                                        r = 0.70f; g = 0.22f; b = 1.00f;
                                        radius = 6.4f; intensity = 1.00f;
                                        clearance = 0.96f;
                                    } else if (path.equals("sea_lantern") || path.equals("conduit") || path.equals("beacon")) {
                                        r = 0.56f; g = 0.88f; b = 1.00f;
                                        radius = 6.4f; intensity = 0.88f;
                                        clearance = 0.96f;
                                    } else if (path.contains("froglight") || path.contains("lamp") || path.contains("jack_o_lantern")) {
                                        r = 1.00f; g = 0.68f; b = 0.26f;
                                        radius = 6.4f; intensity = 0.92f;
                                        clearance = 0.96f;
                                    } else if (path.contains("candle")) {
                                        r = 1.00f; g = 0.60f; b = 0.22f;
                                        yOff = 0.42f;
                                        radius = 4.0f; intensity = 0.60f;
                                        hasHalo = true;
                                    } else if (path.equals("end_rod")) {
                                        r = 0.96f; g = 0.90f; b = 1.00f;
                                        radius = 6.2f; intensity = 0.92f;
                                        hasHalo = true;
                                    } else if (path.equals("nether_portal")) {
                                        r = 0.64f; g = 0.20f; b = 1.00f;
                                        radius = 6.8f; intensity = 0.98f;
                                        clearance = 0.92f;
                                        kind = 1;
                                    } else {
                                        continue;
                                    }

                                    // Smooth forward-cone priority (no hard jump; nearby compact emitters stay pinned)
                                    float invD = (dist2 > 1e-4f) ? (1.0f / (float) Math.sqrt(dist2)) : 1.0f;
                                    float fwdDot = (ddx * fx + ddy * fy + ddz * fz) * invD;
                                    float ft = Math.max(0.0f, Math.min(1.0f, (fwdDot + 0.45f) * 0.69f));
                                    float smoothCone = 2.35f - 1.90f * ft * ft * (3.0f - 2.0f * ft);
                                    float nearLock = Math.max(0.0f, Math.min(1.0f, (dist2 - 36.0f) / 160.0f));
                                    float viewWeight = 1.0f + (smoothCone - 1.0f) * nearLock;
                                    float score = dist2 * viewWeight + ((kind == 2) ? 20.0f : 0.0f);
                                    if (hasHalo) score *= 0.25f;

                                    insertLight(wx, wy + yOff, wz, radius, r, g, b, intensity, score, kind, hasHalo, clearance);
                                }
                            }
                        }
                    }
                }
            }
        }

        activePointLightCount = cachedLightCount;
        activeHandLightIdx = -1;
        for (int i = 0; i < cachedLightCount; i++) {
            int o = i * 4;
            activePointLightPos[o]     = cachedWorldPos[o]     - (float) cam.x;
            activePointLightPos[o + 1] = cachedWorldPos[o + 1] - (float) cam.y;
            activePointLightPos[o + 2] = cachedWorldPos[o + 2] - (float) cam.z;
            activePointLightPos[o + 3] = cachedWorldPos[o + 3];
            activePointLightCol[o]     = cachedCol[o];
            activePointLightCol[o + 1] = cachedCol[o + 1];
            activePointLightCol[o + 2] = cachedCol[o + 2];
            activePointLightCol[o + 3] = cachedCol[o + 3];
            activePointLightClearance[i] = candClearance[i];
            activeHasHalo[i]             = candHasHalo[i];
        }

        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) {
            net.minecraft.item.ItemStack mainSt = mc.player.getMainHandStack();
            net.minecraft.item.ItemStack offSt  = mc.player.getOffHandStack();
            String hPath = "";
            boolean isMain = true;
            if (!mainSt.isEmpty()) {
                String p = Registries.ITEM.getId(mainSt.getItem()).getPath();
                if (p.contains("lantern") || p.contains("torch") || p.contains("campfire") || p.contains("glowstone") || p.contains("shroomlight") || p.contains("froglight") || p.equals("end_rod") || p.equals("blaze_rod")) {
                    hPath = p;
                    isMain = true;
                }
            }
            if (hPath.isEmpty() && !offSt.isEmpty()) {
                String p = Registries.ITEM.getId(offSt.getItem()).getPath();
                if (p.contains("lantern") || p.contains("torch") || p.contains("campfire") || p.contains("glowstone") || p.contains("shroomlight") || p.contains("froglight") || p.equals("end_rod") || p.equals("blaze_rod")) {
                    hPath = p;
                    isMain = false;
                }
            }
            if (!hPath.isEmpty()) {
                float hr = 1.00f, hg = 0.56f, hb = 0.16f, hRad = 7.2f, hInt = 0.92f;
                if (hPath.contains("soul_")) { hr = 0.16f; hg = 0.82f; hb = 1.00f; hRad = 6.6f; hInt = 0.88f; }
                else if (hPath.equals("sea_lantern")) { hr = 0.58f; hg = 0.90f; hb = 1.00f; hRad = 7.0f; hInt = 0.82f; }
                else if (hPath.equals("end_rod")) { hr = 0.94f; hg = 0.88f; hb = 1.00f; hRad = 6.2f; hInt = 0.78f; }

                float rx = (float) Math.cos(yawRad);
                float rz = (float) Math.sin(yawRad);
                float side = isMain ? 0.26f : -0.26f;

                int slot = (activePointLightCount < MAX_POINT_LIGHTS) ? activePointLightCount++ : (MAX_POINT_LIGHTS - 1);
                int o = slot * 4;
                activePointLightPos[o]     = fx * 0.24f + rx * side;
                activePointLightPos[o + 1] = -0.18f + fy * 0.16f;
                activePointLightPos[o + 2] = fz * 0.24f + rz * side;
                activePointLightPos[o + 3] = hRad;
                activePointLightCol[o]     = hr;
                activePointLightCol[o + 1] = hg;
                activePointLightCol[o + 2] = hb;
                activePointLightCol[o + 3] = hInt;
                activePointLightClearance[slot] = 0.42f;
                activeHasHalo[slot]             = false;
                activeHandLightIdx = slot;
            }
        }
    }

    private void insertLight(float wx, float wy, float wz, float rad, float r, float g, float b, float inten, float score, int kind, boolean hasHalo, float clearance) {
        float minSep2 = (kind == 2) ? 14.4f : ((kind == 1) ? 6.76f : 0.0f);
        if (minSep2 > 0.0f) {
            for (int i = 0; i < cachedLightCount; i++) {
                if (candKind[i] != kind) continue;
                int o = i * 4;
                float ex = cachedWorldPos[o] - wx;
                float ey = cachedWorldPos[o + 1] - wy;
                float ez = cachedWorldPos[o + 2] - wz;
                if (ex * ex + ey * ey + ez * ez < minSep2) {
                    if (score < candScore[i]) {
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

        boolean isLava = (kind == 2);
        int slot;

        if (isLava && cachedLavaCount >= MAX_LAVA_LIGHTS) {
            int worstLava = -1;
            float worstScore = -1.0f;
            for (int i = 0; i < cachedLightCount; i++) {
                if (candKind[i] == 2 && candScore[i] > worstScore) {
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
            if (candKind[worst] == 2 && !isLava) cachedLavaCount--;
            else if (candKind[worst] != 2 && isLava) cachedLavaCount++;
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
    private static int createTex2D(int internalFmt, int fmt, int type, int w, int h) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int id = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            int align = (type == GL11.GL_UNSIGNED_BYTE) ? 1 : 4;
            try (GlUnpackGuard ignored = new GlUnpackGuard(align)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, type, (ByteBuffer) null);
            }
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
        }
        return id;
    }

    private static int createFboForTex(int texId) {
        int fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texId, 0);
        if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
            GL30.glDeleteFramebuffers(fbo);
            return 0;
        }
        return fbo;
    }

    private boolean ensureBuffers(int fullW, int fullH, int prevDrawFbo, int prevReadFbo) {
        if (fullW < 16 || fullH < 16) return false;
        if (sceneCopyFbo != 0 && sceneW == fullW && sceneH == fullH) return true;

        if (sceneColorTex != 0) { GL11.glDeleteTextures(sceneColorTex); sceneColorTex = 0; }
        if (sceneCopyFbo != 0)  { GL30.glDeleteFramebuffers(sceneCopyFbo); sceneCopyFbo = 0; }
        if (godrayTex != 0)     { GL11.glDeleteTextures(godrayTex); godrayTex = 0; }
        if (godrayFbo != 0)     { GL30.glDeleteFramebuffers(godrayFbo); godrayFbo = 0; }
        for (int i = 0; i < BLOOM_MIPS; i++) {
            if (bloomTex[i] != 0) { GL11.glDeleteTextures(bloomTex[i]); bloomTex[i] = 0; }
            if (bloomFbo[i] != 0) { GL30.glDeleteFramebuffers(bloomFbo[i]); bloomFbo[i] = 0; }
        }

        sceneW = fullW;
        sceneH = fullH;
        halfW = Math.max(16, fullW / 2);
        halfH = Math.max(16, fullH / 2);

        sceneColorTex = createTex2D(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, sceneW, sceneH);
        sceneCopyFbo  = createFboForTex(sceneColorTex);

        godrayTex = createTex2D(GL30.GL_R11F_G11F_B10F, GL11.GL_RGB, GL11.GL_FLOAT, halfW, halfH);
        godrayFbo = createFboForTex(godrayTex);

        int mw = halfW;
        int mh = halfH;
        boolean ok = (sceneCopyFbo != 0 && godrayFbo != 0);
        for (int i = 0; i < BLOOM_MIPS; i++) {
            bloomW[i] = mw;
            bloomH[i] = mh;
            bloomTex[i] = createTex2D(GL30.GL_R11F_G11F_B10F, GL11.GL_RGB, GL11.GL_FLOAT, mw, mh);
            bloomFbo[i] = createFboForTex(bloomTex[i]);
            if (bloomFbo[i] == 0) ok = false;
            mw = Math.max(4, mw / 2);
            mh = Math.max(4, mh / 2);
        }

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        return ok;
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - e0) / (e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    }

    public void renderPostPass(
        Camera camera,
        CloudUniforms uniforms,
        Matrix4f projMat,
        Matrix4f viewMat,
        int standaloneDepthTex,
        boolean isNether
    ) {
        renderPostPass(camera, uniforms, projMat, viewMat, standaloneDepthTex, isNether, false);
    }

    public void renderPostPass(
        Camera camera,
        CloudUniforms uniforms,
        Matrix4f projMat,
        Matrix4f viewMat,
        int standaloneDepthTex,
        boolean isNether,
        boolean isEnd
    ) {
        if (godrayShader == null || camera == null) return;
        MinecraftClient mc = MinecraftClient.getInstance();
        Framebuffer mcFbo = mc.getFramebuffer();
        if (mcFbo == null) return;

        int fullW = mcFbo.textureWidth;
        int fullH = mcFbo.textureHeight;
        int offscreenDepthTex = (standaloneDepthTex > 0) ? standaloneDepthTex : mcFbo.getDepthAttachment();
        if (fullW < 16 || fullH < 16 || offscreenDepthTex <= 0) return;

        int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);

        if (!ensureBuffers(fullW, fullH, prevDrawFbo, prevReadFbo)) {
            return;
        }

        for (int u = 0; u < 4; u++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            savedTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }

        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, sceneCopyFbo);
        GL30.glBlitFramebuffer(
            0, 0, fullW, fullH,
            0, 0, fullW, fullH,
            GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST
        );

        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        boolean submerged = (camera.getSubmersionType() != CameraSubmersionType.NONE);
        float rainAmt = (isNether || isEnd) ? 0.0f : Math.max(uniforms.rainMorph, uniforms.stormDarken * 0.65f);
        viewNoTrans.set(viewMat);
        viewNoTrans.m30(0.0f).m31(0.0f).m32(0.0f);
        viewProjNoTrans.set(projMat).mul(viewNoTrans);
        invProj.set(projMat).invert();
        sunClip.set(uniforms.sunDir.x * 1000.0f, uniforms.sunDir.y * 1000.0f, uniforms.sunDir.z * 1000.0f, 1.0f);
        viewProjNoTrans.transform(sunClip);

        float sunU = 0.5f, sunV = 0.5f, sunVis = 0.0f;
        if (!isNether && !isEnd && !submerged && sunClip.w > 0.05f && uniforms.crepuscularRays > 0.01f && uniforms.nightFactor < 0.94f) {
            sunU = (sunClip.x / sunClip.w) * 0.5f + 0.5f;
            sunV = (sunClip.y / sunClip.w) * 0.5f + 0.5f;
            float offX = Math.max(0.0f, Math.max(-sunU, sunU - 1.0f));
            float offY = Math.max(0.0f, Math.max(-sunV, sunV - 1.0f));
            float offDist = (float) Math.hypot(offX, offY);
            float elevVis = smoothstep(-0.025f, 0.045f, uniforms.sunDir.y);
            sunVis = smoothstep(0.88f, 0.08f, offDist) * elevVis;
        }

        float godrayStrength = 0.0f;
        if (sunVis > 0.005f) {
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, godrayFbo);
            GL11.glViewport(0, 0, halfW, halfH);
            godrayShader.bind();
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneColorTex);
            godrayShader.setUniform1i("uSceneColorTex", 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, offscreenDepthTex);
            godrayShader.setUniform1i("uSceneDepthTex", 1);

            godrayShader.setUniform3f("uSunScreenUV", sunU, sunV, sunVis);
            godrayShader.setUniform3f("uSunColor", uniforms.sunColor.x, uniforms.sunColor.y, uniforms.sunColor.z);
            godrayShader.setUniform1f("uSunsetFactor", uniforms.sunsetFactor);
            godrayShader.setUniform1f("uDuskFactor", uniforms.duskFactor);
            godrayShader.setUniform1f("uStormDarken", uniforms.stormDarken);
            godrayShader.setUniform1f("uRainMorph", uniforms.rainMorph);
            godrayShader.setUniform1f("uNightFactor", uniforms.nightFactor);
            godrayShader.setUniform1f("uAspect", (float) fullW / Math.max(1.0f, (float) fullH));
            godrayShader.setUniform1i("uFrameIndex", frameIndex);

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            godrayShader.unbind();
            godrayStrength = uniforms.crepuscularRays * (0.30f + 0.36f * uniforms.sunsetFactor);
        }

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
        bloomUpShader.setUniform1f("uFilterRadius", isNether ? 1.68f : (isEnd ? 1.48f : 1.25f));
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
        RenderSystem.disableBlend();

        int visCount = 0;
        float minU = 1.0f, minV = 1.0f, maxU = 0.0f, maxV = 0.0f;
        if (!submerged && activePointLightCount > 0 && standaloneDepthTex > 0) {
            float p00 = Math.abs(projMat.m00()) * 0.5f;
            float p11 = Math.abs(projMat.m11()) * 0.5f;
            for (int i = 0; i < activePointLightCount; i++) {
                if (i == activeHandLightIdx || !activeHasHalo[i]) continue;
                int o = i * 4;
                float rad = activePointLightPos[o + 3];
                tmpVec4.set(activePointLightPos[o], activePointLightPos[o + 1], activePointLightPos[o + 2], 1.0f);
                viewMat.transform(tmpVec4);
                float vx = tmpVec4.x, vy = tmpVec4.y, vz = tmpVec4.z;
                if (vz - rad > -0.05f) continue;

                float scrU = -2.0f, scrV = -2.0f, scrZ = -vz;
                float lMinU, lMinV, lMaxU, lMaxV;
                if (vz + rad > -0.25f) {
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
                    float nearZ = Math.max(-vz - rad * 0.70f, 0.25f);
                    float du = (rad * p00) / nearZ + 0.04f;
                    float dv = (rad * p11) / nearZ + 0.04f;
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
                visScreen[d + 3]  = (float) candKind[i];
                visCount++;
            }
            lightBoundsArr[0] = Math.max(0.0f, minU);
            lightBoundsArr[1] = Math.max(0.0f, minV);
            lightBoundsArr[2] = Math.min(1.0f, maxU);
            lightBoundsArr[3] = Math.min(1.0f, maxV);
        }

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevDrawFbo);
        GL11.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3]);

        compositeShader.bind();
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, sceneColorTex);
        compositeShader.setUniform1i("uSceneColorTex", 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, bloomTex[0]);
        compositeShader.setUniform1i("uBloomTex", 1);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, godrayTex);
        compositeShader.setUniform1i("uGodrayTex", 2);
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, (visCount > 0) ? standaloneDepthTex : 0);
        compositeShader.setUniform1i("uSceneDepthTex", 3);

        compositeShader.setUniformMatrix4f("uInvProj", invProj);
        compositeShader.setUniform2f("uDepthLin", 2.0f * invProj.m23(), invProj.m33() - invProj.m23());
        compositeShader.setUniform2f("uFullInvRes", 1.0f / fullW, 1.0f / fullH);
        compositeShader.setUniform2f("uHalfInvRes", 1.0f / halfW, 1.0f / halfH);
        float bloomAmt = submerged ? 0.14f : (isNether ? 0.66f : (isEnd ? 0.46f : (0.24f + 0.14f * Math.max(uniforms.sunsetFactor, uniforms.nightFactor))));
        float sharpAmt = submerged ? 0.0f : (isNether ? 0.10f : (isEnd ? 0.14f : (0.26f * (1.0f - 0.85f * rainAmt))));
        compositeShader.setUniform1f("uBloomStrength", bloomAmt);
        compositeShader.setUniform1f("uGodrayStrength", godrayStrength);
        compositeShader.setUniform1f("uSharpenStrength", sharpAmt);
        compositeShader.setUniform1f("uNightFactor", uniforms.nightFactor);
        compositeShader.setUniform1f("uTwilightDark", uniforms.twilightDark);
        compositeShader.setUniform1f("uRainMorph", rainAmt);
        compositeShader.setUniform1f("uHazeDensity", uniforms.hazeDensity);
        compositeShader.setUniform1i("uIsNether", isNether ? 1 : 0);
        compositeShader.setUniform1i("uIsEnd", isEnd ? 1 : 0);

        compositeShader.setUniform1i("uPointLightCount", visCount);
        if (visCount > 0) {
            compositeShader.setUniform4fv("uLightBounds", lightBoundsArr);
            compositeShader.setUniform4fv("uPointLightViewPos", visViewPos);
            compositeShader.setUniform4fv("uPointLightCol", visCol);
            compositeShader.setUniform4fv("uPointLightScreen", visScreen);
        }

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        compositeShader.unbind();

        for (int u = 3; u >= 0; u--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedTex2D[u]);
        }
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.enableCull();
        BufferRenderer.resetCurrentVertexBuffer();
        GlStateManager._glUseProgram(0);

        frameIndex = (frameIndex + 1) & 1023;
    }
}