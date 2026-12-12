package com.optim.shader.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.World;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 5-Pass Hardware Early-Z Culled Deep-Space End Sky Engine:
 *   Pass 1: 4-strip 16K-wide starless Galactic Belt (GL_TEXTURE_2D_ARRAY, RGB8) + vacuum sky
 *   Pass 2: Universal manifest-driven Tier 2-4 starless deep-sky plates (CPU frustum-culled 6x6 tangent meshes)
 *   Pass 3: Tier 1 Near-Field Carina OB1 (Cosmic Cliffs, NGC 3293, Great Carina, Mystic Mountain, Eta Carinae)
 *   Pass 4: 211K+ real GPU Gaia DR3 & cluster stars (24-sector CPU frustum-culled, Screen blend)
 *   Pass 5: Deterministic Star-to-Star Deep-Space Comets (parked behind ENABLE_COMETS = false)
 *
 * All CPU decoding (PNGs, 3D volumes, manifest plates, star sectors) runs asynchronously on a
 * background thread at startup so entering the End portal is near-instant with ~78 MB less VRAM.
 */
public class EndSkyPass {
    private static final int CARINA_W = 192, CARINA_H = 128, CARINA_D = 192;
    private static final int NOISE_N  = 64;
    private static final int PLATE_GRID_N = 6;

    private static final boolean ENABLE_COMETS     = false;
    private static final long    COMET_EPOCH_TICKS = 8400L;
    private static final double  COMET_SPAWN_PROB  = 0.80;
    private static final Vector3f HD92206_DIR = new Vector3f(-0.527f, 0.616f, -0.586f).normalize();

    private static final String[] MW_STRIP_FILES = {
        "/assets/optimshader/textures/end/mw_strip_0.png",
        "/assets/optimshader/textures/end/mw_strip_1.png",
        "/assets/optimshader/textures/end/mw_strip_2.png",
        "/assets/optimshader/textures/end/mw_strip_3.png"
    };

    private static final int NUM_SECTORS = 24;
    private static final float[] QUAD_CORNERS = {
        -1.0f, -1.0f,
         1.0f, -1.0f,
         1.0f,  1.0f,
        -1.0f, -1.0f,
         1.0f,  1.0f,
        -1.0f,  1.0f
    };

    private static final float[][] VOL_BOUNDS = {
        {   0.00f,   1.00f, -17.00f,  32.5f }, // Bit 0: Cascade 1 — Cosmic Cliffs + Gum 31 AABB
        {  15.00f,   5.00f,  75.00f, 248.0f }, // Bit 1: Cascade 2 — Carina Complex AABB
        {  69.52f, -23.82f, 147.73f,  19.0f }, // Bit 2: Micro-Vol — Mystic Mountain + Carina IR Wall
        {   8.30f,  40.44f, 190.07f,   2.8f }  // Bit 3: Micro-Vol — True-scale Eta Carinae Homunculus
    };

    private static final class DecodedImg {
        final ByteBuffer pixels;
        final int w, h, channels;
        DecodedImg(ByteBuffer pixels, int w, int h, int channels) {
            this.pixels = pixels; this.w = w; this.h = h; this.channels = channels;
        }
        void free() { if (pixels != null) STBImage.stbi_image_free(pixels); }
    }

    private static final class PreloadedPlateSpec {
        final DecodedImg img;
        final float dx, dy, dz, spanX, spanY, roll, gain, occlude;
        PreloadedPlateSpec(DecodedImg img, float dx, float dy, float dz, float spanX, float spanY, float roll, float gain, float occlude) {
            this.img = img; this.dx = dx; this.dy = dy; this.dz = dz;
            this.spanX = spanX; this.spanY = spanY; this.roll = roll; this.gain = gain; this.occlude = occlude;
        }
    }

    private static final class PreloadedEndData {
        ByteBuffer noiseVol;
        ByteBuffer carinaVol;
        DecodedImg cliffsWide, cliffsCore, carinaDetail, mysticWide, mysticDetail, gemDetail, homunculusDetail, milkyWay;
        DecodedImg[] mwStrips;
        final List<PreloadedPlateSpec> plates = new ArrayList<>();

        FloatBuffer starVerts;
        int starCount;
        float[] anchorDirs = new float[0];
        int anchorCount = 0;
        final int[] secFirst = new int[NUM_SECTORS];
        final int[] secCount = new int[NUM_SECTORS];
        final float[] secCx = new float[NUM_SECTORS];
        final float[] secCy = new float[NUM_SECTORS];
        final float[] secCz = new float[NUM_SECTORS];
        final float[] secRad = new float[NUM_SECTORS];

        void freeAll() {
            if (noiseVol != null) { MemoryUtil.memFree(noiseVol); noiseVol = null; }
            if (carinaVol != null) { MemoryUtil.memFree(carinaVol); carinaVol = null; }
            if (cliffsWide != null) { cliffsWide.free(); cliffsWide = null; }
            if (cliffsCore != null) { cliffsCore.free(); cliffsCore = null; }
            if (carinaDetail != null) { carinaDetail.free(); carinaDetail = null; }
            if (mysticWide != null) { mysticWide.free(); mysticWide = null; }
            if (mysticDetail != null) { mysticDetail.free(); mysticDetail = null; }
            if (gemDetail != null) { gemDetail.free(); gemDetail = null; }
            if (homunculusDetail != null) { homunculusDetail.free(); homunculusDetail = null; }
            if (milkyWay != null) { milkyWay.free(); milkyWay = null; }
            if (mwStrips != null) {
                for (int i = 0; i < mwStrips.length; i++) {
                    if (mwStrips[i] != null) { mwStrips[i].free(); mwStrips[i] = null; }
                }
                mwStrips = null;
            }
            for (PreloadedPlateSpec p : plates) { if (p.img != null) p.img.free(); }
            plates.clear();
            if (starVerts != null) { MemoryUtil.memFree(starVerts); starVerts = null; }
        }
    }

    private static final class ManifestPlate {
        final int texId;
        final float dx, dy, dz;
        final float sinHalfRad;
        final float gain, occlude;
        final Matrix4f basis;

        ManifestPlate(int texId, float dx, float dy, float dz, float spanXDeg, float spanYDeg, float rollDeg, float gain, float occlude) {
            this.texId = texId;
            this.dx = dx; this.dy = dy; this.dz = dz;
            this.gain = gain; this.occlude = occlude;

            float halfW = (float) Math.tan(Math.toRadians(spanXDeg * 0.5));
            float halfH = (float) Math.tan(Math.toRadians(spanYDeg * 0.5));
            float diagRad = (float) Math.atan(Math.sqrt(halfW * halfW + halfH * halfH));
            this.sinHalfRad = (float) Math.sin(Math.min(diagRad, Math.PI * 0.49));

            Vector3f fwd = new Vector3f(dx, dy, dz).normalize();
            Vector3f refUp = (Math.abs(fwd.y) < 0.99f) ? new Vector3f(0f, 1f, 0f) : new Vector3f(0f, 0f, -1f);
            Vector3f right0 = new Vector3f(fwd).cross(refUp).normalize();
            Vector3f up0 = new Vector3f(right0).cross(fwd).normalize();

            float ct = (float) Math.cos(Math.toRadians(rollDeg));
            float st = (float) Math.sin(Math.toRadians(rollDeg));
            Vector3f right = new Vector3f(
                right0.x * ct + up0.x * st,
                right0.y * ct + up0.y * st,
                right0.z * ct + up0.z * st
            ).mul(halfW);
            Vector3f up = new Vector3f(
                -right0.x * st + up0.x * ct,
                -right0.y * st + up0.y * ct,
                -right0.z * st + up0.z * ct
            ).mul(halfH);

            this.basis = new Matrix4f(
                right.x, right.y, right.z, 0f,
                up.x,    up.y,    up.z,    0f,
                fwd.x,   fwd.y,   fwd.z,   0f,
                0f,      0f,      0f,      1f
            );
        }
    }

    private static final class CometState {
        boolean active = false;
        long    epochId = -1;
        float   progress = 0f;
        float   perihelionAu = 0.6f;

        final Vector3f headDir = new Vector3f();
        final Vector3f ionDir  = new Vector3f();
        final Vector3f perpDir = new Vector3f();
        final Vector3f cullCenter = new Vector3f();
        final Matrix4f basis = new Matrix4f();
        float cullSinHalf = 0.25f;

        float antiTailDirX = -1f, antiTailDirY = 0f;
        float coreBright = 0f, comaBright = 0f, tailBright = 0f;
        float ionLen = 0.10f, dustLen = 0.08f;
        float dustSlope = 0.12f, dustBend = 0.28f, dustWidth = 0.14f;
        float dustRatio = 0.8f, ionRatio = 0.8f, comaGreen = 0.7f, antiTailAmt = 0f;
        float cometSeed = 0f;
    }

    private SkyShaderProgram bgShader;
    private SkyShaderProgram plateShader;
    private SkyShaderProgram skyShader;
    private SkyShaderProgram starShader;
    private SkyShaderProgram cometShader;

    private int plateVao = 0;
    private int plateVbo = 0;
    private int plateVertCount = 0;

    private int volCarinaTex = 0;
    private int volNoiseTex = 0;

    private int cliffsWideTex = 0;       private boolean hasCliffsWide = false;
    private int cliffsCoreTex = 0;       private boolean hasCliffsCore = false;
    private int carinaDetailTex = 0;     private boolean hasCarinaDetail = false;
    private int mysticWideTex = 0;       private boolean hasMysticWide = false;
    private int mysticDetailTex = 0;     private boolean hasMysticDetail = false;
    private int gemDetailTex = 0;        private boolean hasGemDetail = false;
    private int homunculusDetailTex = 0; private boolean hasHomunculusDetail = false;
    private int milkyWayTex = 0;         private boolean hasMilkyWayTex = false;
    private int mwBeltArrayTex = 0;      private boolean hasMwBelt = false;

    private final List<ManifestPlate> manifestPlates = new ArrayList<>();

    private volatile PreloadedEndData preloadedData = null;
    private CompletableFuture<Void> preloadFuture = null;

    private float[] cometAnchorDirs = new float[0];
    private int     cometAnchorCount = 0;
    private final CometState activeComet = new CometState();
    private long  lastWorldTick = Long.MIN_VALUE;
    private float lastWorldTickElapsed = 0f;
    private long  lastLoggedCometKey = Long.MIN_VALUE;

    private int starVao = 0;
    private int starVbo = 0;
    private boolean starsLoaded = false;
    private final int[] sectorFirstVertex = new int[NUM_SECTORS];
    private final int[] sectorVertexCount = new int[NUM_SECTORS];
    private final float[] sectorCenterX = new float[NUM_SECTORS];
    private final float[] sectorCenterY = new float[NUM_SECTORS];
    private final float[] sectorCenterZ = new float[NUM_SECTORS];
    private final float[] sectorRadius  = new float[NUM_SECTORS];

    private final Matrix4f invProj = new Matrix4f();
    private final Matrix4f invView = new Matrix4f();
    private final Vector3f tmpDir = new Vector3f();
    private final float[] planeNx = new float[5];
    private final float[] planeNy = new float[5];
    private final float[] planeNz = new float[5];
    private final int[] viewportBuf = new int[4];

    public synchronized void preloadAsync() {
        if (volNoiseTex != 0 || preloadFuture != null || preloadedData != null) return;
        preloadFuture = CompletableFuture.runAsync(() -> {
            long t0 = System.nanoTime();
            PreloadedEndData d = decodeAllCpuAssets();
            preloadedData = d;
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[OptimShader] Async-preloaded End sky CPU assets in " + ms + "ms");
        }, r -> {
            Thread t = new Thread(r, "OptimShader-EndSkyPreload");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
    }

    private static DecodedImg decodePng(String path, int desiredChannels) {
        ByteBuffer raw = null;
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is == null) return null;
            byte[] bytes = is.readAllBytes();
            raw = MemoryUtil.memAlloc(bytes.length);
            raw.put(bytes).flip();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer w = stack.mallocInt(1), h = stack.mallocInt(1), c = stack.mallocInt(1);
                STBImage.stbi_set_flip_vertically_on_load(false);
                ByteBuffer px = STBImage.stbi_load_from_memory(raw, w, h, c, desiredChannels);
                if (px == null) return null;
                return new DecodedImg(px, w.get(0), h.get(0), desiredChannels);
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (raw != null) MemoryUtil.memFree(raw);
        }
    }

    private static ByteBuffer readVolumeRaw(String path, int expectedW, int expectedH, int expectedD) {
        long expectedBytes = (long) expectedW * expectedH * expectedD * 4L;
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is != null) {
                byte[] bytes = is.readAllBytes();
                if (bytes.length == expectedBytes) {
                    ByteBuffer buf = MemoryUtil.memAlloc(bytes.length);
                    buf.put(bytes).flip();
                    return buf;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static PreloadedEndData decodeAllCpuAssets() {
        PreloadedEndData d = new PreloadedEndData();
        d.noiseVol = buildMicroNoiseBuffer(NOISE_N);
        d.carinaVol = readVolumeRaw("/assets/optimshader/textures/end/carina_complex_3d.raw", CARINA_W, CARINA_H, CARINA_D);

        d.cliffsWide       = decodePng("/assets/optimshader/textures/end/cosmic_cliffs_wide_detail.png", 4);
        d.cliffsCore       = decodePng("/assets/optimshader/textures/end/cosmic_cliffs_detail.png", 3);
        d.carinaDetail     = decodePng("/assets/optimshader/textures/end/carina_detail.png", 4);
        d.mysticWide       = decodePng("/assets/optimshader/textures/end/mystic_wide_detail.png", 4);
        d.mysticDetail     = decodePng("/assets/optimshader/textures/end/mystic_detail.png", 4);
        d.gemDetail        = decodePng("/assets/optimshader/textures/end/gem_cluster_detail.png", 4);
        d.homunculusDetail = decodePng("/assets/optimshader/textures/end/homunculus_detail.png", 4);
        d.milkyWay         = decodePng("/assets/optimshader/textures/end/milkyway_starless_4k.png", 3);

        DecodedImg[] strips = new DecodedImg[MW_STRIP_FILES.length];
        boolean stripsOk = true;
        for (int i = 0; i < MW_STRIP_FILES.length; i++) {
            strips[i] = decodePng(MW_STRIP_FILES[i], 3);
            if (strips[i] == null || (i > 0 && (strips[i].w != strips[0].w || strips[i].h != strips[0].h))) {
                stripsOk = false;
                break;
            }
        }
        if (stripsOk) {
            d.mwStrips = strips;
        } else {
            for (DecodedImg s : strips) { if (s != null) s.free(); }
        }

        decodeManifestPlates("/assets/optimshader/textures/end/end_sky_manifest.json", d.plates);
        decodeStarsToBuffer(d);
        return d;
    }

    private static void decodeManifestPlates(String manifestPath, List<PreloadedPlateSpec> out) {
        try (InputStream is = EndSkyPass.class.getResourceAsStream(manifestPath)) {
            if (is == null) return;
            String jsonText = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonElement root = JsonParser.parseString(jsonText);
            JsonArray arr = null;
            if (root.isJsonArray()) {
                arr = root.getAsJsonArray();
            } else if (root.isJsonObject()) {
                JsonObject ro = root.getAsJsonObject();
                for (String key : new String[]{"plates", "objects", "entries", "items"}) {
                    if (ro.has(key) && ro.get(key).isJsonArray()) { arr = ro.get(key).getAsJsonArray(); break; }
                }
            }
            if (arr == null) return;

            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject o = el.getAsJsonObject();
                String rawFile = getJsonString(o, "file", "filename", "texture", "path");
                if (rawFile == null || rawFile.isEmpty()) continue;
                String baseName = rawFile.substring(Math.max(rawFile.lastIndexOf('/'), rawFile.lastIndexOf('\\')) + 1);

                float dx = getJsonFloat(o, 0f, "dx");
                float dy = getJsonFloat(o, 0f, "dy");
                float dz = getJsonFloat(o, -1f, "dz");
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len < 1e-5f) continue;
                dx /= len; dy /= len; dz /= len;

                float spanX = getJsonFloat(o, 2.0f, "spanXDeg", "span_x_deg", "widthDeg");
                float spanY = getJsonFloat(o, spanX, "spanYDeg", "span_y_deg", "heightDeg");
                float roll  = getJsonFloat(o, 0f, "rollDeg", "roll_deg", "roll");
                float gain  = getJsonFloat(o, 1.0f, "gain", "brightness");
                float occl  = getJsonFloat(o, 0.72f, "occlude", "occlusion");

                DecodedImg img = decodePng("/assets/optimshader/textures/end/" + baseName, 4);
                if (img != null) {
                    out.add(new PreloadedPlateSpec(img, dx, dy, dz, spanX, spanY, roll, gain, occl));
                }
            }
        } catch (Exception e) {
            System.err.println("[OptimShader] Failed loading manifest " + manifestPath + ": " + e.getMessage());
        }
    }

    private static void decodeStarsToBuffer(PreloadedEndData out) {
        List<float[]> rows = loadBinaryStars("/assets/optimshader/textures/end/end_stars.bin");
        if (rows == null || rows.isEmpty()) rows = loadCsvStars("/assets/optimshader/textures/end/end_gaia_stars.csv");
        if (rows == null || rows.isEmpty()) return;

        List<float[]> anchorCandidates = new ArrayList<>(1024);
        for (float[] s : rows) {
            if (s[7] < 0.5f && s[6] >= 0.20f && s[6] <= 0.46f && s[1] > -0.22f) {
                anchorCandidates.add(s);
            }
        }
        int anchorCap = Math.min(anchorCandidates.size(), 1024);
        if (anchorCap > 0) {
            out.anchorDirs = new float[anchorCap * 3];
            out.anchorCount = anchorCap;
            int step = Math.max(1, anchorCandidates.size() / anchorCap);
            for (int i = 0; i < anchorCap; i++) {
                float[] s = anchorCandidates.get((i * step) % anchorCandidates.size());
                out.anchorDirs[i * 3]     = s[0];
                out.anchorDirs[i * 3 + 1] = s[1];
                out.anchorDirs[i * 3 + 2] = s[2];
            }
        }

        List<float[]> keptSpikes = new ArrayList<>(24);
        final float minSpikeDot = 0.99905f;
        for (float[] s : rows) {
            if (s[7] > 0.5f) {
                boolean tooClose = false;
                for (float[] k : keptSpikes) {
                    if (s[0] * k[0] + s[1] * k[1] + s[2] * k[2] > minSpikeDot) { tooClose = true; break; }
                }
                if (tooClose) s[7] = 0.0f;
                else keptSpikes.add(s);
            }
        }

        @SuppressWarnings("unchecked")
        List<float[]>[] buckets = new ArrayList[NUM_SECTORS];
        for (int i = 0; i < NUM_SECTORS; i++) buckets[i] = new ArrayList<>();
        for (float[] s : rows) buckets[directionToSector(s[0], s[1], s[2])].add(s);

        final int floatsPerVert = 10;
        FloatBuffer data = MemoryUtil.memAllocFloat(rows.size() * 6 * floatsPerVert);
        int cursorVert = 0;
        for (int sec = 0; sec < NUM_SECTORS; sec++) {
            List<float[]> list = buckets[sec];
            out.secFirst[sec] = cursorVert;
            out.secCount[sec] = list.size() * 6;
            if (list.isEmpty()) { out.secRad[sec] = 0f; continue; }
            float sx = 0f, sy = 0f, sz = 0f;
            for (float[] s : list) {
                sx += s[0]; sy += s[1]; sz += s[2];
                for (int c = 0; c < 6; c++) {
                    data.put(s[0]).put(s[1]).put(s[2]);
                    data.put(s[3]).put(s[4]).put(s[5]);
                    data.put(QUAD_CORNERS[c * 2]).put(QUAD_CORNERS[c * 2 + 1]);
                    data.put(s[6]).put(s[7]);
                }
            }
            cursorVert += list.size() * 6;
            float len = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
            if (len < 1e-5f) {
                out.secCx[sec] = 0f; out.secCy[sec] = 0f; out.secCz[sec] = -1f; out.secRad[sec] = 2f;
            } else {
                float cx = sx / len, cy = sy / len, cz = sz / len;
                out.secCx[sec] = cx; out.secCy[sec] = cy; out.secCz[sec] = cz;
                float maxD2 = 0f;
                for (float[] s : list) {
                    float dx = s[0] - cx, dy = s[1] - cy, dz = s[2] - cz;
                    float d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 > maxD2) maxD2 = d2;
                }
                out.secRad[sec] = (float) Math.sqrt(maxD2);
            }
        }
        data.flip();
        out.starVerts = data;
        out.starCount = rows.size();
    }

    public void ensureInit() {
        if (bgShader == null) {
            bgShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/end_sky.vsh",
                "/assets/optimshader/shaders/end_sky_bg.fsh"
            );
        }
        if (plateShader == null) {
            plateShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/end_plate.vsh",
                "/assets/optimshader/shaders/end_plate.fsh"
            );
        }
        if (skyShader == null) {
            skyShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/end_sky.vsh",
                "/assets/optimshader/shaders/end_sky.fsh"
            );
        }
        if (starShader == null) {
            starShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/end_stars.vsh",
                "/assets/optimshader/shaders/end_stars.fsh"
            );
        }
        if (ENABLE_COMETS && cometShader == null) {
            cometShader = new SkyShaderProgram(
                "/assets/optimshader/shaders/end_comet.vsh",
                "/assets/optimshader/shaders/end_comet.fsh"
            );
        }
        if (plateVao == 0) {
            createPlateGridMesh(PLATE_GRID_N);
        }
        if (volNoiseTex == 0) {
            CompletableFuture<Void> pf;
            synchronized (this) {
                pf = preloadFuture;
                preloadFuture = null;
            }
            if (pf != null) {
                try { pf.join(); } catch (Exception ignored) {}
            }
            PreloadedEndData data = preloadedData;
            preloadedData = null;
            if (data == null) {
                data = decodeAllCpuAssets();
            }

            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE12);
            int prev3D  = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
            int prev2D  = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevArr = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
            try {
                long tUp = System.nanoTime();
                volNoiseTex = uploadVolume3D(data.noiseVol, NOISE_N, NOISE_N, NOISE_N, GL11.GL_REPEAT);
                if (data.carinaVol != null) {
                    volCarinaTex = uploadVolume3D(data.carinaVol, CARINA_W, CARINA_H, CARINA_D, GL12.GL_CLAMP_TO_EDGE);
                } else {
                    ByteBuffer fb = MemoryUtil.memAlloc(4);
                    try { fb.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0).flip(); volCarinaTex = uploadVolume3D(fb, 1, 1, 1, GL12.GL_CLAMP_TO_EDGE); }
                    finally { MemoryUtil.memFree(fb); }
                }

                if (data.cliffsWide != null)       { cliffsWideTex       = uploadTexture2D(data.cliffsWide, false);       hasCliffsWide = true; }       else { cliffsWideTex = createEmpty2D(); }
                if (data.cliffsCore != null)       { cliffsCoreTex       = uploadTexture2D(data.cliffsCore, false);       hasCliffsCore = true; }       else { cliffsCoreTex = createEmpty2D(); }
                if (data.carinaDetail != null)     { carinaDetailTex     = uploadTexture2D(data.carinaDetail, false);     hasCarinaDetail = true; }     else { carinaDetailTex = createEmpty2D(); }
                if (data.mysticWide != null)       { mysticWideTex       = uploadTexture2D(data.mysticWide, false);       hasMysticWide = true; }       else { mysticWideTex = createEmpty2D(); }
                if (data.mysticDetail != null)     { mysticDetailTex     = uploadTexture2D(data.mysticDetail, false);     hasMysticDetail = true; }     else { mysticDetailTex = createEmpty2D(); }
                if (data.gemDetail != null)        { gemDetailTex        = uploadTexture2D(data.gemDetail, false);        hasGemDetail = true; }        else { gemDetailTex = createEmpty2D(); }
                if (data.homunculusDetail != null) { homunculusDetailTex = uploadTexture2D(data.homunculusDetail, false); hasHomunculusDetail = true; } else { homunculusDetailTex = createEmpty2D(); }
                if (data.milkyWay != null)         { milkyWayTex         = uploadTexture2D(data.milkyWay, true);          hasMilkyWayTex = true; }      else { milkyWayTex = createEmpty2D(); }

                if (data.mwStrips != null) {
                    mwBeltArrayTex = uploadMwBeltArray(data.mwStrips);
                    hasMwBelt = (mwBeltArrayTex != 0);
                }
                if (!hasMwBelt) { mwBeltArrayTex = createEmpty2DArray(); }

                for (PreloadedPlateSpec p : data.plates) {
                    int tex = uploadTexture2D(p.img, false);
                    if (tex != 0) {
                        manifestPlates.add(new ManifestPlate(tex, p.dx, p.dy, p.dz, p.spanX, p.spanY, p.roll, p.gain, p.occlude));
                    }
                }

                if (data.starVerts != null && !starsLoaded) {
                    starsLoaded = true;
                    uploadStarVbo(data);
                }

                long upMs = (System.nanoTime() - tUp) / 1_000_000L;
                System.out.println("[OptimShader] Uploaded End sky GPU assets (" + manifestPlates.size()
                    + " plates, " + data.starCount + " stars, RGB8 Galactic Belt) in " + upMs + "ms");
            } finally {
                data.freeAll();
                GL11.glBindTexture(GL12.GL_TEXTURE_3D, prev3D);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D);
                GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArr);
                GL13.glActiveTexture(prevActive);
                RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            }
        }
    }

    private static int uploadTexture2D(DecodedImg img, boolean repeatHorizontal) {
        if (img == null || img.pixels == null) return 0;
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, repeatHorizontal ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        int intFmt = (img.channels == 3) ? GL11.GL_RGB8 : GL11.GL_RGBA8;
        int pixFmt = (img.channels == 3) ? GL11.GL_RGB  : GL11.GL_RGBA;
        try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, intFmt, img.w, img.h, 0, pixFmt, GL11.GL_UNSIGNED_BYTE, img.pixels);
        }
        GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
        return tex;
    }

    private static int uploadMwBeltArray(DecodedImg[] strips) {
        int w0 = strips[0].w, h0 = strips[0].h;
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, tex);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
            GL12.glTexImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, GL11.GL_RGB8, w0, h0, strips.length, 0, GL11.GL_RGB, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            for (int layer = 0; layer < strips.length; layer++) {
                GL12.glTexSubImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, w0, h0, 1, GL11.GL_RGB, GL11.GL_UNSIGNED_BYTE, strips[layer].pixels);
            }
        }
        GL30.glGenerateMipmap(GL30.GL_TEXTURE_2D_ARRAY);
        return tex;
    }

    private void uploadStarVbo(PreloadedEndData data) {
        cometAnchorDirs = data.anchorDirs;
        cometAnchorCount = data.anchorCount;
        System.arraycopy(data.secFirst, 0, sectorFirstVertex, 0, NUM_SECTORS);
        System.arraycopy(data.secCount, 0, sectorVertexCount, 0, NUM_SECTORS);
        System.arraycopy(data.secCx,    0, sectorCenterX,     0, NUM_SECTORS);
        System.arraycopy(data.secCy,    0, sectorCenterY,     0, NUM_SECTORS);
        System.arraycopy(data.secCz,    0, sectorCenterZ,     0, NUM_SECTORS);
        System.arraycopy(data.secRad,   0, sectorRadius,      0, NUM_SECTORS);

        final int floatsPerVert = 10;
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            starVao = GL30.glGenVertexArrays();
            starVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(starVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, starVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, data.starVerts, GL15.GL_STATIC_DRAW);
            int stride = floatsPerVert * Float.BYTES;
            GL20.glEnableVertexAttribArray(0); GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GL20.glEnableVertexAttribArray(1); GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GL20.glEnableVertexAttribArray(2); GL20.glVertexAttribPointer(2, 2, GL11.GL_FLOAT, false, stride, 6L * Float.BYTES);
            GL20.glEnableVertexAttribArray(3); GL20.glVertexAttribPointer(3, 2, GL11.GL_FLOAT, false, stride, 8L * Float.BYTES);
        } finally {
            GL30.glBindVertexArray(prevVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
        }
    }

    // ========================================================================
    // Deterministic Star-to-Star Keplerian Deep-Space Comet Physics (Parked)
    // ========================================================================
    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static double rand01(long state) {
        return ((mix64(state) >>> 11) * (1.0 / (1L << 53)));
    }

    private static double smoothstepD(double e0, double e1, double x) {
        double t = Math.max(0.0, Math.min(1.0, (x - e0) / (e1 - e0)));
        return t * t * (3.0 - 2.0 * t);
    }

    private static double solveBarker(double m) {
        double half3M = 1.5 * m;
        double root = Math.sqrt(1.0 + half3M * half3M);
        return Math.cbrt(half3M + root) + Math.cbrt(half3M - root);
    }

    private void getAnchorStarDir(int idx, Vector3f out) {
        if (cometAnchorCount > 0) {
            int i = Math.floorMod(idx, cometAnchorCount) * 3;
            out.set(cometAnchorDirs[i], cometAnchorDirs[i + 1], cometAnchorDirs[i + 2]);
            return;
        }
        double u = rand01(idx * 0x9E3779B97F4A7C15L) * 2.0 - 1.0;
        double a = rand01(idx * 0x9E3779B97F4A7C15L + 17L) * Math.PI * 2.0;
        double r = Math.sqrt(Math.max(0.0, 1.0 - u * u));
        out.set((float) (r * Math.cos(a)), (float) (0.15 + 0.65 * Math.abs(u)), (float) (r * Math.sin(a))).normalize();
    }

    private static Vector3f evalOrbitDir(Vector3f s0, Vector3f s1, Vector3f orbitN, double s, double bowRad, Vector3f out) {
        double dot = Math.max(-0.999, Math.min(0.999, s0.dot(s1)));
        double omega = Math.acos(dot);
        double sinO = Math.sin(omega);
        float w0, w1;
        if (sinO < 1e-4) {
            w0 = (float) (1.0 - s);
            w1 = (float) s;
        } else {
            w0 = (float) (Math.sin((1.0 - s) * omega) / sinO);
            w1 = (float) (Math.sin(s * omega) / sinO);
        }
        float bow = (float) (Math.sin(Math.PI * s) * bowRad);
        out.set(
            s0.x * w0 + s1.x * w1 + orbitN.x * bow,
            s0.y * w0 + s1.y * w1 + orbitN.y * bow,
            s0.z * w0 + s1.z * w1 + orbitN.z * bow
        ).normalize();
        return out;
    }

    private static String formatCompass(Vector3f d) {
        double az = Math.toDegrees(Math.atan2(d.x, -d.z));
        if (az < 0.0) az += 360.0;
        double el = Math.toDegrees(Math.asin(Math.max(-1.0, Math.min(1.0, d.y))));
        String[] dirs = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
        String card = dirs[(int) Math.round(az / 45.0) & 7];
        return String.format("Az %.0f deg %s, El %+.0f deg", az, card, el);
    }

    private boolean evaluateCometEpoch(long epoch, double worldTicks, long worldSeed, CometState out) {
        long h = mix64(worldSeed ^ (epoch * 0x9E3779B97F4A7C15L) ^ 0xC0AE7B123456789AL);
        if (rand01(h + 1L) > COMET_SPAWN_PROB) return false;

        double startOffset = 200.0 + rand01(h + 2L) * 2400.0;
        double duration    = 3200.0 + rand01(h + 3L) * 2600.0;
        double startTick   = (double) epoch * (double) COMET_EPOCH_TICKS + startOffset;
        double endTick     = startTick + duration;
        if (worldTicks < startTick || worldTicks > endTick) return false;

        int poolN = Math.max(cometAnchorCount, 256);
        int idx0 = (int) Math.floorMod(mix64(h + 11L), poolN);
        Vector3f s0 = new Vector3f();
        Vector3f s1 = new Vector3f();
        getAnchorStarDir(idx0, s0);

        int idx1 = (idx0 + 37) % poolN;
        for (int attempt = 0; attempt < 28; attempt++) {
            int cand = (int) Math.floorMod(mix64(h + 23L + attempt * 7L), poolN);
            getAnchorStarDir(cand, s1);
            float dp = s0.dot(s1);
            if (dp > -0.28f && dp < 0.85f && (s0.y + s1.y) > -0.25f) { idx1 = cand; break; }
        }
        getAnchorStarDir(idx1, s1);

        Vector3f orbitN = new Vector3f(s0).cross(s1);
        if (orbitN.lengthSquared() < 1e-5f) orbitN.set(0f, 1f, 0f);
        else orbitN.normalize();

        double bowRad = (rand01(h + 5L) * 2.0 - 1.0) * 0.22;
        double qAu    = 0.34 + rand01(h + 6L) * 0.68;
        double mMax   = 2.6 + rand01(h + 7L) * 1.4;

        double uLin = (worldTicks - startTick) / duration;
        double tau  = uLin * 2.0 - 1.0;
        double dCur = solveBarker(tau * mMax);
        double dMax = solveBarker(mMax);
        double s    = (Math.atan(dCur) / Math.atan(dMax)) * 0.5 + 0.5;

        Vector3f head = evalOrbitDir(s0, s1, orbitN, s, bowRad, out.headDir);
        double eps = 0.0025;
        Vector3f pPrev = evalOrbitDir(s0, s1, orbitN, Math.max(0.0, s - eps), bowRad, new Vector3f());
        Vector3f pNext = evalOrbitDir(s0, s1, orbitN, Math.min(1.0, s + eps), bowRad, new Vector3f());
        Vector3f velTan = pNext.sub(pPrev);
        velTan.fma(-velTan.dot(head), head);
        if (velTan.lengthSquared() < 1e-8f) velTan.set(orbitN);
        else velTan.normalize();

        double rAu      = qAu * (1.0 + dCur * dCur);
        double activity = Math.max(0.0, Math.min(1.0, Math.pow(qAu / rAu, 1.55)));
        double brightMul = 0.52 + 0.92 * Math.pow(0.45 / Math.max(qAu, 0.28), 0.62);

        double starEnv = smoothstepD(0.0, 0.055, s) * smoothstepD(1.0, 0.945, s);
        double comaEnv = smoothstepD(0.04, 0.24, s) * smoothstepD(0.96, 0.76, s);
        double tailEnv = smoothstepD(0.08, 0.34, s) * smoothstepD(0.92, 0.66, s);

        out.active       = true;
        out.epochId      = epoch;
        out.progress     = (float) uLin;
        out.perihelionAu = (float) qAu;

        out.coreBright   = (float) (starEnv * (0.16 + 1.40 * activity * brightMul));
        out.comaBright   = (float) (comaEnv * Math.pow(activity, 1.15) * brightMul);
        out.tailBright   = (float) (tailEnv * Math.pow(activity, 1.32) * brightMul);

        Vector3f antiStar3D = new Vector3f(-HD92206_DIR.x, -HD92206_DIR.y, -HD92206_DIR.z).fma(-0.08f, velTan).normalize();
        Vector3f ionProj = new Vector3f(antiStar3D).fma(-antiStar3D.dot(head), head);
        float foreshorten = ionProj.length();
        if (foreshorten < 0.12f) {
            ionProj.set(-velTan.x, -velTan.y, -velTan.z);
            foreshorten = 0.28f;
        }
        ionProj.normalize();
        out.ionDir.set(ionProj);
        out.perpDir.set(head).cross(out.ionDir).normalize();

        float negVelY = (-velTan.x * out.perpDir.x - velTan.y * out.perpDir.y - velTan.z * out.perpDir.z);
        float curveSign = (negVelY >= 0f) ? 1f : -1f;
        float curveAmt  = Math.max(0.18f, Math.min(0.92f, Math.abs(negVelY)));

        float atX = velTan.dot(out.ionDir);
        float atY = velTan.dot(out.perpDir);
        float atL = (float) Math.sqrt(atX * atX + atY * atY);
        if (atL > 1e-4f) { out.antiTailDirX = atX / atL; out.antiTailDirY = atY / atL; }
        else             { out.antiTailDirX = -1f;       out.antiTailDirY = 0f; }

        float scaleMul   = (float) ((0.65 + rand01(h + 8L) * 0.95) * Math.pow(0.55 / Math.max(qAu, 0.30), 0.45));
        float perspScale = 0.32f + 0.68f * Math.min(1.0f, foreshorten);
        float growth     = (float) (tailEnv * (0.28 + 0.72 * Math.pow(activity, 0.85)));

        out.ionLen       = Math.max(0.015f, Math.min(0.28f, 0.145f * scaleMul * perspScale * growth));
        out.dustLen      = Math.max(0.014f, Math.min(0.24f, 0.118f * scaleMul * (0.45f + 0.55f * perspScale) * growth));
        out.dustSlope    = curveSign * (0.06f + 0.11f * curveAmt);
        out.dustBend     = curveSign * (0.18f + 0.28f * curveAmt);
        out.dustWidth    = 0.11f + (float) rand01(h + 9L) * 0.08f;
        out.dustRatio    = 0.48f + (float) rand01(h + 10L) * 0.52f;
        out.ionRatio     = 0.48f + (float) rand01(h + 12L) * 0.52f;
        out.comaGreen    = 0.35f + (float) rand01(h + 13L) * 0.65f;
        out.antiTailAmt  = (rand01(h + 14L) < 0.28) ? (float) (0.25 + 0.35 * activity) : 0.0f;
        out.cometSeed    = (float) rand01(h + 15L) * 100.0f;

        float antiLen = (out.antiTailAmt > 0.01f) ? (out.dustLen * 0.42f) : 0.0f;
        float xMin = -Math.max(0.036f, antiLen + 0.028f);
        float xMax = Math.max(out.ionLen, out.dustLen) * 1.38f + 0.032f;

        float xTip = out.dustLen * 1.32f;
        float yTip = out.dustSlope * xTip + out.dustBend * out.dustLen * (1.32f * 1.32f);
        float yPad = out.dustLen * out.dustWidth * 2.15f + 0.045f;
        float yMin = Math.min(-yPad, yTip - yPad);
        float yMax = Math.max( yPad, yTip + yPad);

        float cx = 0.5f * (xMin + xMax);
        float cy = 0.5f * (yMin + yMax);
        float hx = Math.min(0.55f, 0.5f * (xMax - xMin));
        float hy = Math.min(0.55f, 0.5f * (yMax - yMin));

        float c2x = head.x + out.ionDir.x * cx + out.perpDir.x * cy;
        float c2y = head.y + out.ionDir.y * cx + out.perpDir.y * cy;
        float c2z = head.z + out.ionDir.z * cx + out.perpDir.z * cy;
        out.basis.set(
            out.ionDir.x * hx,  out.ionDir.y * hx,  out.ionDir.z * hx,  0f,
            out.perpDir.x * hy, out.perpDir.y * hy, out.perpDir.z * hy, 0f,
            c2x,                c2y,                c2z,                0f,
            0f,                 0f,                 0f,                 1f
        );
        out.cullCenter.set(c2x, c2y, c2z).normalize();
        float diag = (float) Math.atan(Math.sqrt(hx * hx + hy * hy));
        out.cullSinHalf = (float) Math.sin(Math.min(diag + 0.04f, Math.PI * 0.49));
        return true;
    }

    private void updateCometState(double smoothTicks, long worldSeed) {
        activeComet.active = false;
        long curEpoch = Math.floorDiv((long) Math.floor(smoothTicks), COMET_EPOCH_TICKS);
        if (!evaluateCometEpoch(curEpoch, smoothTicks, worldSeed, activeComet)) {
            evaluateCometEpoch(curEpoch - 1L, smoothTicks, worldSeed, activeComet);
        }
        long logKey = activeComet.active ? (activeComet.epochId * 2L + 1L) : (curEpoch * 2L);
        if (logKey != lastLoggedCometKey) {
            lastLoggedCometKey = logKey;
            if (activeComet.active) {
                System.out.println(String.format(
                    "[OptimShader] Comet #%d ACTIVE (%.0f%% transit, q=%.2f AU, %s)",
                    activeComet.epochId, activeComet.progress * 100f,
                    activeComet.perihelionAu, formatCompass(activeComet.headDir)
                ));
            }
        }
    }

    private void createPlateGridMesh(int n) {
        plateVertCount = n * n * 6;
        FloatBuffer buf = MemoryUtil.memAllocFloat(plateVertCount * 2);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            float step = 1.0f / n;
            for (int iy = 0; iy < n; iy++) {
                float v0 = iy * step, v1 = (iy + 1) * step;
                for (int ix = 0; ix < n; ix++) {
                    float u0 = ix * step, u1 = (ix + 1) * step;
                    buf.put(u0).put(v0).put(u1).put(v0).put(u1).put(v1);
                    buf.put(u0).put(v0).put(u1).put(v1).put(u0).put(v1);
                }
            }
            buf.flip();
            plateVao = GL30.glGenVertexArrays();
            plateVbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(plateVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, plateVbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, buf, GL15.GL_STATIC_DRAW);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 2, GL11.GL_FLOAT, false, 2 * Float.BYTES, 0L);
        } finally {
            GL30.glBindVertexArray(prevVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            MemoryUtil.memFree(buf);
        }
    }

    private static float getJsonFloat(JsonObject obj, float defVal, String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.get(k).isJsonNull()) {
                JsonElement el = obj.get(k);
                if (el.isJsonPrimitive()) {
                    if (el.getAsJsonPrimitive().isBoolean()) return el.getAsBoolean() ? 0.78f : 0.0f;
                    return el.getAsFloat();
                }
            }
        }
        return defVal;
    }

    private static String getJsonString(JsonObject obj, String... keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.get(k).isJsonNull()) return obj.get(k).getAsString();
        }
        return null;
    }

    private static int createEmpty2DArray() {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, tex);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        ByteBuffer fb = MemoryUtil.memAlloc(12);
        try {
            for (int i = 0; i < 12; i++) fb.put((byte) 0);
            fb.flip();
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                GL12.glTexImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, GL11.GL_RGB8, 1, 1, 4, 0, GL11.GL_RGB, GL11.GL_UNSIGNED_BYTE, fb);
            }
        } finally { MemoryUtil.memFree(fb); }
        return tex;
    }

    private static int uploadVolume3D(ByteBuffer pixels, int w, int h, int d, int wrapMode) {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, tex);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, wrapMode);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, wrapMode);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, wrapMode);
        try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
            GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL11.GL_RGBA8, w, h, d, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
        }
        return tex;
    }

    private static int createEmpty2D() {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        ByteBuffer fb = MemoryUtil.memAlloc(4);
        try {
            fb.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0).flip();
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 1, 1, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, fb);
            }
        } finally { MemoryUtil.memFree(fb); }
        return tex;
    }

    private static float hash3(int x, int y, int z, int seed) {
        int n = x * 374761393 + y * 668265263 + z * 2147483647 + seed * 1274126177;
        n = (n ^ (n >>> 13)) * 1274126177;
        return ((n ^ (n >>> 16)) & 0x7FFFFFFF) / (float) 0x7FFFFFFF;
    }

    private static float tileNoise3(float fx, float fy, float fz, int period, int seed) {
        int ix = (int) Math.floor(fx), iy = (int) Math.floor(fy), iz = (int) Math.floor(fz);
        float tx = fx - ix; tx = tx * tx * (3f - 2f * tx);
        float ty = fy - iy; ty = ty * ty * (3f - 2f * ty);
        float tz = fz - iz; tz = tz * tz * (3f - 2f * tz);
        int x0 = Math.floorMod(ix, period), x1 = Math.floorMod(ix + 1, period);
        int y0 = Math.floorMod(iy, period), y1 = Math.floorMod(iy + 1, period);
        int z0 = Math.floorMod(iz, period), z1 = Math.floorMod(iz + 1, period);
        float c000 = hash3(x0, y0, z0, seed), c100 = hash3(x1, y0, z0, seed);
        float c010 = hash3(x0, y1, z0, seed), c110 = hash3(x1, y1, z0, seed);
        float c001 = hash3(x0, y0, z1, seed), c101 = hash3(x1, y0, z1, seed);
        float c011 = hash3(x0, y1, z1, seed), c111 = hash3(x1, y1, z1, seed);
        float c00 = c000 + (c100 - c000) * tx, c10 = c010 + (c110 - c010) * tx;
        float c01 = c001 + (c101 - c001) * tx, c11 = c011 + (c111 - c011) * tx;
        float c0 = c00 + (c10 - c00) * ty, c1 = c01 + (c11 - c01) * ty;
        return c0 + (c1 - c0) * tz;
    }

    private static float tileWorley3(float fx, float fy, float fz, int period, int seed) {
        int ix = (int) Math.floor(fx), iy = (int) Math.floor(fy), iz = (int) Math.floor(fz);
        float minD2 = 9f;
        for (int dz = -1; dz <= 1; dz++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int cx = Math.floorMod(ix + dx, period), cy = Math.floorMod(iy + dy, period), cz = Math.floorMod(iz + dz, period);
                    float px = (ix + dx) + hash3(cx, cy, cz, seed);
                    float py = (iy + dy) + hash3(cx, cy, cz, seed + 17);
                    float pz = (iz + dz) + hash3(cx, cy, cz, seed + 31);
                    float d2 = (px - fx) * (px - fx) + (py - fy) * (py - fy) + (pz - fz) * (pz - fz);
                    if (d2 < minD2) minD2 = d2;
                }
            }
        }
        return Math.max(0f, 1f - (float) Math.sqrt(minD2));
    }

    private static byte toByte(float v) { return (byte) Math.max(0, Math.min(255, Math.round(v * 255f))); }

    private static ByteBuffer buildMicroNoiseBuffer(int n) {
        ByteBuffer buf = MemoryUtil.memAlloc(n * n * n * 4);
        float inv = 1f / n;
        for (int z = 0; z < n; z++) {
            float uz = z * inv;
            for (int y = 0; y < n; y++) {
                float uy = y * inv;
                for (int x = 0; x < n; x++) {
                    float ux = x * inv;
                    float fbm = 0.54f * tileNoise3(ux * 4, uy * 4, uz * 4, 4, 1)
                              + 0.30f * tileNoise3(ux * 8, uy * 8, uz * 8, 8, 2)
                              + 0.16f * tileNoise3(ux * 16, uy * 16, uz * 16, 16, 3);
                    float worley = 0.65f * tileWorley3(ux * 4, uy * 4, uz * 4, 4, 11)
                                 + 0.35f * tileWorley3(ux * 8, uy * 8, uz * 8, 8, 19);
                    float r0 = 1f - Math.abs(tileNoise3(ux * 6, uy * 6, uz * 6, 6, 23) * 2f - 1f);
                    float r1 = 1f - Math.abs(tileNoise3(ux * 12, uy * 12, uz * 12, 12, 29) * 2f - 1f);
                    float ridge = 0.62f * r0 * r0 + 0.38f * r1 * r1;
                    float warp = tileNoise3(ux * 5, uy * 5, uz * 5, 5, 41);
                    buf.put(toByte(fbm)).put(toByte(worley)).put(toByte(ridge)).put(toByte(warp));
                }
            }
        }
        buf.flip();
        return buf;
    }

    private static int directionToSector(float dx, float dy, float dz) {
        float ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
        int face; float u, v;
        if (ax >= ay && ax >= az)      { face = (dx >= 0f) ? 0 : 1; u = dz / ax; v = dy / ax; }
        else if (ay >= ax && ay >= az) { face = (dy >= 0f) ? 2 : 3; u = dx / ay; v = dz / ay; }
        else                           { face = (dz >= 0f) ? 4 : 5; u = dx / az; v = dy / az; }
        return face * 4 + (((u >= 0f) ? 1 : 0) + ((v >= 0f) ? 2 : 0));
    }

    private static List<float[]> loadBinaryStars(String path) {
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is == null) return null;
            byte[] bytes = is.readAllBytes();
            if (bytes.length < 8 || bytes[0] != 'S' || bytes[1] != 'T' || bytes[2] != 'A' || bytes[3] != 'R') return null;
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            bb.position(4);
            int count = Math.min(bb.getInt(), (bytes.length - 8) / 16);
            List<float[]> rows = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                float dx = bb.getFloat(), dy = bb.getFloat(), dz = bb.getFloat();
                float r = (bb.get() & 0xFF) / 255f, g = (bb.get() & 0xFF) / 255f, b = (bb.get() & 0xFF) / 255f;
                int packed = bb.get() & 0xFF;
                float mag = (packed & 0x7F) / 127f, spk = ((packed & 0x80) != 0) ? 1f : 0f;
                float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (len < 1e-5f) continue;
                rows.add(new float[]{dx / len, dy / len, dz / len, r, g, b, mag, spk});
            }
            return rows;
        } catch (Exception e) { return null; }
    }

    private static List<float[]> loadCsvStars(String path) {
        List<float[]> rows = new ArrayList<>(4096);
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is == null) return rows;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line; boolean header = true;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    if (header) { header = false; if (line.startsWith("dx") || line.startsWith("\uFEFFdx")) continue; }
                    String[] p = line.split(",");
                    if (p.length < 8) continue;
                    float dx = Float.parseFloat(p[0]), dy = Float.parseFloat(p[1]), dz = Float.parseFloat(p[2]);
                    float r = Float.parseFloat(p[3]), g = Float.parseFloat(p[4]), b = Float.parseFloat(p[5]);
                    float mag = Float.parseFloat(p[6]), spk = Float.parseFloat(p[7]);
                    float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (len < 1e-5f) continue;
                    float maxC = Math.max(r, Math.max(g, b));
                    if (maxC > 1e-4f) { r /= maxC; g /= maxC; b /= maxC; }
                    rows.add(new float[]{dx / len, dy / len, dz / len, r, g, b, mag, spk});
                }
            }
        } catch (Exception ignored) {}
        return rows;
    }

    private void buildViewFrustumPlanes(float tanHalfX, float tanHalfY) {
        float invLenX = 1f / (float) Math.sqrt(1f + tanHalfX * tanHalfX);
        float invLenY = 1f / (float) Math.sqrt(1f + tanHalfY * tanHalfY);
        planeNx[0] = 0f;       planeNy[0] = 0f;       planeNz[0] = -1f;
        planeNx[1] =  invLenX; planeNy[1] = 0f;       planeNz[1] = -tanHalfX * invLenX;
        planeNx[2] = -invLenX; planeNy[2] = 0f;       planeNz[2] = -tanHalfX * invLenX;
        planeNx[3] = 0f;       planeNy[3] =  invLenY; planeNz[3] = -tanHalfY * invLenY;
        planeNx[4] = 0f;       planeNy[4] = -invLenY; planeNz[4] = -tanHalfY * invLenY;
    }

    private boolean isUnitConeVisible(Matrix4f viewMat, float wx, float wy, float wz, float sinHalfAngle) {
        tmpDir.set(wx, wy, wz);
        viewMat.transformDirection(tmpDir);
        float margin = -(sinHalfAngle + 0.05f);
        for (int i = 0; i < 5; i++) {
            if (planeNx[i] * tmpDir.x + planeNy[i] * tmpDir.y + planeNz[i] * tmpDir.z < margin) return false;
        }
        return true;
    }

    private int computeVisibleVolumeMask(Matrix4f viewMat) {
        int mask = 0;
        for (int i = 0; i < VOL_BOUNDS.length; i++) {
            float cx = VOL_BOUNDS[i][0], cy = VOL_BOUNDS[i][1], cz = VOL_BOUNDS[i][2], r = VOL_BOUNDS[i][3];
            float dist = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (dist <= r || isUnitConeVisible(viewMat, cx / dist, cy / dist, cz / dist, Math.min(1f, r / dist))) {
                mask |= (1 << i);
            }
        }
        return mask;
    }

    public void render(Matrix4f projMat, Matrix4f viewMat, float elapsedSec) {
        ensureInit();
        if (bgShader == null || skyShader == null || volNoiseTex == 0) return;

        double smoothTicks = 0.0;
        if (ENABLE_COMETS) {
            long worldTicks = 0L;
            long worldSeed  = 0x5EEDC0DE1234L;
            boolean paused  = false;
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc != null) {
                paused = mc.isPaused();
                if (mc.world != null) worldTicks = mc.world.getTime();
                IntegratedServer srv = mc.getServer();
                if (srv != null) {
                    ServerWorld endW = srv.getWorld(World.END);
                    if (endW != null) worldSeed = endW.getSeed();
                } else if (mc.getCurrentServerEntry() != null && mc.getCurrentServerEntry().address != null) {
                    worldSeed = mc.getCurrentServerEntry().address.hashCode() * 0x9E3779B97F4A7C15L;
                }
            }
            if (worldTicks != lastWorldTick) {
                lastWorldTick = worldTicks;
                lastWorldTickElapsed = elapsedSec;
            }
            float subTick = paused ? 0f : Math.max(0f, Math.min(0.99f, (elapsedSec - lastWorldTickElapsed) * 20.0f));
            smoothTicks = (double) worldTicks + (double) subTick;
            updateCometState(smoothTicks, worldSeed);
        }

        invProj.set(projMat).invert();
        invView.set(viewMat).invert();
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewportBuf);

        float tanHalfX = 1f / Math.max(Math.abs(projMat.m00()), 1e-4f);
        float tanHalfY = 1f / Math.max(Math.abs(projMat.m11()), 1e-4f);
        float fovDeg = (float) Math.toDegrees(2.0 * Math.atan(tanHalfY));
        float zoomFactor = Math.max(0f, Math.min(1.5f, (70f - fovDeg) / 40f));

        buildViewFrustumPlanes(tanHalfX, tanHalfY);
        int visibleMask = computeVisibleVolumeMask(viewMat);

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prev2D0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevArr0 = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int prev3D1 = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        int prev2D1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        int prev3D2 = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);

        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        // PASS 1: Vacuum Space + 4-Strip Starless Galactic Belt (RGB8)
        GL13.glActiveTexture(GL13.GL_TEXTURE0); GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, mwBeltArrayTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, milkyWayTex);

        bgShader.bind();
        bgShader.setUniformMatrix4f("uInvProj", invProj);
        bgShader.setUniformMatrix4f("uInvViewMat", invView);
        bgShader.setUniform1f("uZoomFactor", zoomFactor);
        bgShader.setUniform1i("uHasMwBelt", hasMwBelt ? 1 : 0);
        bgShader.setUniform1i("uHasMilkyWayTex", hasMilkyWayTex ? 1 : 0);
        bgShader.setUniform1i("uMwBelt", 0);
        bgShader.setUniform1i("uMilkyWayTex", 1);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        bgShader.unbind();

        // PASS 2: All 16 Tier 2-4 Starless Manifest Plates (CPU Frustum-Culled)
        if (plateShader != null && plateVao != 0 && !manifestPlates.isEmpty()) {
            RenderSystem.enableBlend();
            RenderSystem.blendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);

            plateShader.bind();
            GL30.glBindVertexArray(plateVao);
            plateShader.setUniformMatrix4f("uProjMat", projMat);
            plateShader.setUniformMatrix4f("uViewMat", viewMat);
            plateShader.setUniform1f("uZoomFactor", zoomFactor);
            plateShader.setUniform1i("uPlateTex", 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);

            for (int i = 0; i < manifestPlates.size(); i++) {
                ManifestPlate p = manifestPlates.get(i);
                if (!isUnitConeVisible(viewMat, p.dx, p.dy, p.dz, p.sinHalfRad)) continue;
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, p.texId);
                plateShader.setUniformMatrix4f("uPlateBasis", p.basis);
                plateShader.setUniform1f("uGain", p.gain);
                plateShader.setUniform1f("uOcclude", p.occlude);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, plateVertCount);
            }
            plateShader.unbind();
        }

        // PASS 3: Tier 1 Near-Field Carina OB1
        if (visibleMask != 0) {
            RenderSystem.enableBlend();
            RenderSystem.blendFunc(GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);

            GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL12.GL_TEXTURE_3D, volCarinaTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL12.GL_TEXTURE_3D, volNoiseTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE3); GL11.glBindTexture(GL11.GL_TEXTURE_2D, cliffsWideTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE4); GL11.glBindTexture(GL11.GL_TEXTURE_2D, cliffsCoreTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE5); GL11.glBindTexture(GL11.GL_TEXTURE_2D, carinaDetailTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE6); GL11.glBindTexture(GL11.GL_TEXTURE_2D, mysticWideTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE7); GL11.glBindTexture(GL11.GL_TEXTURE_2D, mysticDetailTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE8); GL11.glBindTexture(GL11.GL_TEXTURE_2D, gemDetailTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE9); GL11.glBindTexture(GL11.GL_TEXTURE_2D, homunculusDetailTex);

            skyShader.bind();
            skyShader.setUniformMatrix4f("uInvProj", invProj);
            skyShader.setUniformMatrix4f("uInvViewMat", invView);
            skyShader.setUniform1f("uTime", elapsedSec);
            skyShader.setUniform1f("uFovDeg", fovDeg);
            skyShader.setUniform1f("uZoomFactor", zoomFactor);
            skyShader.setUniform1i("uVisibleMask", visibleMask);
            skyShader.setUniform1i("uHasCliffsWide", hasCliffsWide ? 1 : 0);
            skyShader.setUniform1i("uHasCliffsCore", hasCliffsCore ? 1 : 0);
            skyShader.setUniform1i("uHasCarinaDetail", hasCarinaDetail ? 1 : 0);
            skyShader.setUniform1i("uHasMysticWide", hasMysticWide ? 1 : 0);
            skyShader.setUniform1i("uHasMysticDetail", hasMysticDetail ? 1 : 0);
            skyShader.setUniform1i("uHasGemDetail", hasGemDetail ? 1 : 0);
            skyShader.setUniform1i("uHasHomunculusDetail", hasHomunculusDetail ? 1 : 0);
            skyShader.setUniform1i("uVolCarina", 1);
            skyShader.setUniform1i("uVolNoise", 2);
            skyShader.setUniform1i("uCliffsWide", 3);
            skyShader.setUniform1i("uCliffsCore", 4);
            skyShader.setUniform1i("uCarinaDetail", 5);
            skyShader.setUniform1i("uMysticWide", 6);
            skyShader.setUniform1i("uMysticDetail", 7);
            skyShader.setUniform1i("uGemDetail", 8);
            skyShader.setUniform1i("uHomunculusDetail", 9);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            skyShader.unbind();

            for (int u = 9; u >= 3; u--) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            }
        }

        // PASS 4: 211K+ Real GPU Gaia DR3 & Cluster Stars
        if (starShader != null && starVao != 0) {
            RenderSystem.enableBlend();
            RenderSystem.blendFunc(GL11.GL_ONE_MINUS_DST_COLOR, GL11.GL_ONE);

            starShader.bind();
            GL30.glBindVertexArray(starVao);
            starShader.setUniformMatrix4f("uProjMat", projMat);
            starShader.setUniformMatrix4f("uViewMat", viewMat);
            starShader.setUniform1f("uViewportW", (float) Math.max(viewportBuf[2], 1));
            starShader.setUniform1f("uViewportH", (float) Math.max(viewportBuf[3], 1));
            starShader.setUniform1f("uZoomFactor", zoomFactor);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, cliffsWideTex);
            starShader.setUniform1i("uCliffsWide", 0);
            starShader.setUniform1i("uHasCliffsWide", hasCliffsWide ? 1 : 0);

            for (int sec = 0; sec < NUM_SECTORS; sec++) {
                int count = sectorVertexCount[sec];
                if (count <= 0) continue;
                if (isUnitConeVisible(viewMat, sectorCenterX[sec], sectorCenterY[sec], sectorCenterZ[sec], sectorRadius[sec])) {
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, sectorFirstVertex[sec], count);
                }
            }
            starShader.unbind();
        }

        // PASS 5: Deterministic Star-to-Star Deep-Space Comets (Parked behind ENABLE_COMETS)
        if (ENABLE_COMETS && cometShader != null && plateVao != 0 && activeComet.active && activeComet.coreBright > 0.002f) {
            if (isUnitConeVisible(viewMat, activeComet.cullCenter.x, activeComet.cullCenter.y, activeComet.cullCenter.z, activeComet.cullSinHalf)) {
                RenderSystem.enableBlend();
                RenderSystem.blendFunc(GL11.GL_ONE_MINUS_DST_COLOR, GL11.GL_ONE);

                cometShader.bind();
                GL30.glBindVertexArray(plateVao);
                cometShader.setUniformMatrix4f("uProjMat", projMat);
                cometShader.setUniformMatrix4f("uViewMat", viewMat);
                cometShader.setUniformMatrix4f("uCometBasis", activeComet.basis);
                cometShader.setUniform3f("uHeadDir", activeComet.headDir.x, activeComet.headDir.y, activeComet.headDir.z);
                cometShader.setUniform3f("uIonDir",  activeComet.ionDir.x,  activeComet.ionDir.y,  activeComet.ionDir.z);
                cometShader.setUniform3f("uPerpDir", activeComet.perpDir.x, activeComet.perpDir.y, activeComet.perpDir.z);
                cometShader.setUniform2f("uAntiTailDir", activeComet.antiTailDirX, activeComet.antiTailDirY);
                cometShader.setUniform1f("uCoreBright",  activeComet.coreBright);
                cometShader.setUniform1f("uComaBright",  activeComet.comaBright);
                cometShader.setUniform1f("uTailBright",  activeComet.tailBright);
                cometShader.setUniform1f("uIonLen",      activeComet.ionLen);
                cometShader.setUniform1f("uDustLen",     activeComet.dustLen);
                cometShader.setUniform1f("uDustSlope",   activeComet.dustSlope);
                cometShader.setUniform1f("uDustBend",    activeComet.dustBend);
                cometShader.setUniform1f("uDustWidth",   activeComet.dustWidth);
                cometShader.setUniform1f("uDustRatio",   activeComet.dustRatio);
                cometShader.setUniform1f("uIonRatio",    activeComet.ionRatio);
                cometShader.setUniform1f("uComaGreen",   activeComet.comaGreen);
                cometShader.setUniform1f("uAntiTailAmt", activeComet.antiTailAmt);
                cometShader.setUniform1f("uCometSeed",   activeComet.cometSeed);
                cometShader.setUniform1f("uTime",        (float) (smoothTicks / 20.0));
                cometShader.setUniform1f("uZoomFactor",  zoomFactor);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, plateVertCount);
                cometShader.unbind();
            }
        }

        RenderSystem.disableBlend();
        GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL12.GL_TEXTURE_3D, prev3D2);
        GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL12.GL_TEXTURE_3D, prev3D1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D1);
        GL13.glActiveTexture(GL13.GL_TEXTURE0); GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D0); GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArr0);
        GL13.glActiveTexture(prevActive);
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        RenderSystem.depthMask(true);
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.enableCull();
        BufferRenderer.resetCurrentVertexBuffer();
        GlStateManager._glUseProgram(0);
    }
}