package com.optim.shader.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.systems.RenderSystem;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class EndSkyPass {
    private static final int CARINA_W = 192, CARINA_H = 128, CARINA_D = 192;
    private static final int NOISE_N  = 64;
    private static final int PLATE_GRID_N = 6;
    private static final int NUM_SECTORS = 24;
    private static final int PLATES_PER_FRAME = 3;

    private static final String[] MW_STRIP_FILES = {
        "/assets/optimshader/textures/end/mw_strip_0.png",
        "/assets/optimshader/textures/end/mw_strip_1.png",
        "/assets/optimshader/textures/end/mw_strip_2.png",
        "/assets/optimshader/textures/end/mw_strip_3.png"
    };



    private static final float[][] VOL_BOUNDS = {
        {   0.00f,   1.00f, -17.00f,  32.5f },
        {  15.00f,   5.00f,  75.00f, 248.0f },
        {  69.52f, -23.82f, 147.73f,  19.0f },
        {   8.30f,  40.44f, 190.07f,   2.8f }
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
        DecodedImg img;
        final float dx, dy, dz, spanX, spanY, roll, gain, occlude;
        PreloadedPlateSpec(DecodedImg img, float dx, float dy, float dz, float spanX, float spanY, float roll, float gain, float occlude) {
            this.img = img; this.dx = dx; this.dy = dy; this.dz = dz;
            this.spanX = spanX; this.spanY = spanY; this.roll = roll; this.gain = gain; this.occlude = occlude;
        }
        void free() { if (img != null) { img.free(); img = null; } }
    }

    private static final class PreloadedHeavyAssets {
        ByteBuffer noiseVol;
        ByteBuffer carinaVol;
        DecodedImg cliffsWide, cliffsCore, carinaDetail, mysticWide, mysticDetail, gemDetail, homunculusDetail;
        final List<PreloadedPlateSpec> plates = new ArrayList<>();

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
            for (PreloadedPlateSpec p : plates) p.free();
            plates.clear();
        }
    }

    private static final class PreloadedBeltAssets {
        DecodedImg[] mwStrips;
        DecodedImg milkyWay;
        void freeAll() {
            if (milkyWay != null) { milkyWay.free(); milkyWay = null; }
            if (mwStrips != null) {
                for (int i = 0; i < mwStrips.length; i++) {
                    if (mwStrips[i] != null) { mwStrips[i].free(); mwStrips[i] = null; }
                }
                mwStrips = null;
            }
        }
    }

    private static final class ManifestPlate {
        final int texId;
        final float dx, dy, dz;
        final float sinHalfRad;
        final float gain, occlude;
        final Matrix4f basis;
        float fade = 0.0f;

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

    private SkyShaderProgram bgShader;
    private SkyShaderProgram plateShader;
    private SkyShaderProgram skyShader;
    private SkyShaderProgram starShader;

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

    private boolean baseInitialized = false;
    private boolean volumesReady = false;
    private float beltFade = 0.0f;
    private float volFade = 0.0f;
    private long lastRenderNanos = 0L;
    private volatile boolean destroyed = false;
    private volatile PreloadedBeltAssets readyBeltAssets = null;
    private PreloadedBeltAssets activeBeltUpload = null;
    private volatile PreloadedHeavyAssets readyHeavyAssets = null;
    private PreloadedHeavyAssets activeUpload = null;
    private int uploadStage = 0;
    private int plateUploadCursor = 0;
    private ExecutorService decodePool = null;
    private CompletableFuture<Void> beltLoadFuture = null;
    private CompletableFuture<Void> heavyLoadFuture = null;

    private synchronized ExecutorService getDecodePool() {
        if (decodePool == null || decodePool.isShutdown()) {
            int threads = Math.max(2, Math.min(3, Runtime.getRuntime().availableProcessors() / 2));
            decodePool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "OptimShader-EndDecode");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
        }
        return decodePool;
    }

    private synchronized void shutdownDecodePool() {
        ExecutorService pool = decodePool;
        decodePool = null;
        if (pool != null && !pool.isShutdown()) {
            pool.shutdown();
        }
    }

    private int starDirVbo = 0;
    private int starColVbo = 0;
    private int starDirTboTex = 0;
    private int starColTboTex = 0;
    private boolean starsLoaded = false;
    private final int[] sectorFirstStar = new int[NUM_SECTORS];
    private final int[] sectorStarCount = new int[NUM_SECTORS];
    private final int[] sectorBaseCount = new int[NUM_SECTORS];
    private final float[] sectorCenterX = new float[NUM_SECTORS];
    private final float[] sectorCenterY = new float[NUM_SECTORS];
    private final float[] sectorCenterZ = new float[NUM_SECTORS];
    private final float[] sectorRadius  = new float[NUM_SECTORS];

    private final Vector3f tmpDir = new Vector3f();
    private final float[] planeNx = new float[5];
    private final float[] planeNy = new float[5];
    private final float[] planeNz = new float[5];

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

    private PreloadedBeltAssets decodeBeltAssetsParallel() {
        PreloadedBeltAssets b = new PreloadedBeltAssets();
        if (destroyed) return null;
        ExecutorService pool = getDecodePool();
        @SuppressWarnings("unchecked")
        CompletableFuture<DecodedImg>[] futures = new CompletableFuture[MW_STRIP_FILES.length];
        for (int i = 0; i < MW_STRIP_FILES.length; i++) {
            final String path = MW_STRIP_FILES[i];
            futures[i] = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng(path, 4), pool);
        }
        DecodedImg[] strips = new DecodedImg[MW_STRIP_FILES.length];
        boolean stripsOk = true;
        for (int i = 0; i < MW_STRIP_FILES.length; i++) {
            try {
                strips[i] = futures[i].join();
            } catch (Exception e) {
                strips[i] = null;
            }
            if (destroyed || strips[i] == null || (stripsOk && i > 0 && (strips[i].w != strips[0].w || strips[i].h != strips[0].h))) {
                stripsOk = false;
            }
        }
        if (stripsOk) {
            b.mwStrips = strips;
            return b;
        }
        for (DecodedImg s : strips) { if (s != null) s.free(); }
        if (destroyed) return null;
        b.milkyWay = decodePng("/assets/optimshader/textures/end/milkyway_starless_4k.png", 4);
        if (destroyed) { b.freeAll(); return null; }
        return b;
    }

    private PreloadedHeavyAssets decodeHeavyAssetsCpu() {
        PreloadedHeavyAssets d = new PreloadedHeavyAssets();
        if (destroyed) return null;
        ExecutorService pool = getDecodePool();
        CompletableFuture<ByteBuffer> fNoise  = CompletableFuture.supplyAsync(() -> destroyed ? null : buildMicroNoiseBuffer(NOISE_N), pool);
        CompletableFuture<ByteBuffer> fCarVol = CompletableFuture.supplyAsync(() -> destroyed ? null : readVolumeRaw("/assets/optimshader/textures/end/carina_complex_3d.raw", CARINA_W, CARINA_H, CARINA_D), pool);
        CompletableFuture<DecodedImg> fCW  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/cosmic_cliffs_wide_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fCC  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/cosmic_cliffs_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fCD  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/carina_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fMW  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/mystic_wide_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fMD  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/mystic_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fGD  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/gem_cluster_detail.png", 4), pool);
        CompletableFuture<DecodedImg> fHD  = CompletableFuture.supplyAsync(() -> destroyed ? null : decodePng("/assets/optimshader/textures/end/homunculus_detail.png", 4), pool);

        decodeManifestPlates("/assets/optimshader/textures/end/end_sky_manifest.json", d.plates);
        d.noiseVol         = fNoise.join();
        d.carinaVol        = fCarVol.join();
        d.cliffsWide       = fCW.join();
        d.cliffsCore       = fCC.join();
        d.carinaDetail     = fCD.join();
        d.mysticWide       = fMW.join();
        d.mysticDetail     = fMD.join();
        d.gemDetail        = fGD.join();
        d.homunculusDetail = fHD.join();
        if (destroyed) { d.freeAll(); return null; }
        return d;
    }

    private void decodeManifestPlates(String manifestPath, List<PreloadedPlateSpec> out) {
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
                if (destroyed) return;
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

    private void ensureBaseAndStreamHeavy() {
        if (destroyed) return;
        if (!baseInitialized) {
            baseInitialized = true;
            long t0 = System.nanoTime();
            bgShader = new SkyShaderProgram("/assets/optimshader/shaders/end_sky.vsh", "/assets/optimshader/shaders/end_sky_bg.fsh");
            plateShader = new SkyShaderProgram("/assets/optimshader/shaders/end_plate.vsh", "/assets/optimshader/shaders/end_plate.fsh");
            skyShader = new SkyShaderProgram("/assets/optimshader/shaders/end_sky.vsh", "/assets/optimshader/shaders/end_sky.fsh");
            starShader = new SkyShaderProgram("/assets/optimshader/shaders/end_stars.vsh", "/assets/optimshader/shaders/end_stars.fsh");
            createPlateGridMesh(PLATE_GRID_N);

            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE12);
            int prev2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevArr = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
            try {
                cliffsWideTex = createEmpty2D();
                cliffsCoreTex = createEmpty2D();
                carinaDetailTex = createEmpty2D();
                mysticWideTex = createEmpty2D();
                mysticDetailTex = createEmpty2D();
                gemDetailTex = createEmpty2D();
                homunculusDetailTex = createEmpty2D();
                milkyWayTex = createEmpty2D();
                mwBeltArrayTex = createEmpty2DArray();
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D);
                GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArr);
                GL13.glActiveTexture(prevActive);
            }

            loadInstancedStarVbo();
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("[OptimShader] Instant End base ready (zero-GC 16B stars) in " + ms + "ms; streaming nebula plates async...");

            ExecutorService pool = getDecodePool();
            beltLoadFuture = CompletableFuture.runAsync(() -> {
                long tb0 = System.nanoTime();
                PreloadedBeltAssets b = decodeBeltAssetsParallel();
                if (b != null) {
                    if (destroyed) b.freeAll();
                    else {
                        readyBeltAssets = b;
                        System.out.println("[OptimShader] Decoded End Milky Way belt in " + ((System.nanoTime() - tb0) / 1_000_000L) + "ms");
                    }
                }
            }, pool);
            heavyLoadFuture = beltLoadFuture.whenCompleteAsync((ignoredBelt, beltErr) -> {
                try {
                    if (destroyed) return;
                    long td0 = System.nanoTime();
                    PreloadedHeavyAssets d = decodeHeavyAssetsCpu();
                    if (d != null) {
                        if (destroyed) d.freeAll();
                        else {
                            readyHeavyAssets = d;
                            System.out.println("[OptimShader] Decoded End Carina & plates in " + ((System.nanoTime() - td0) / 1_000_000L) + "ms");
                        }
                    }
                } finally {
                    shutdownDecodePool();
                }
            }, pool);
        }
        if (activeBeltUpload == null && readyBeltAssets != null) {
            activeBeltUpload = readyBeltAssets;
            readyBeltAssets = null;
        }
        if (activeBeltUpload != null) {
            uploadNextBeltSlice();
            return;
        }
        if (activeUpload == null && readyHeavyAssets != null) {
            activeUpload = readyHeavyAssets;
            readyHeavyAssets = null;
            uploadStage = 0;
            plateUploadCursor = 0;
        }
        if (activeUpload != null) {
            uploadNextHeavySlice();
        }
    }

    private void uploadNextBeltSlice() {
        PreloadedBeltAssets data = activeBeltUpload;
        activeBeltUpload = null;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE12);
        int prev2D  = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevArr = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        try {
            if (data.mwStrips != null) {
                if (mwBeltArrayTex != 0) GL11.glDeleteTextures(mwBeltArrayTex);
                mwBeltArrayTex = uploadMwBeltArrayAtomic(data.mwStrips);
                hasMwBelt = (mwBeltArrayTex != 0);
            } else if (data.milkyWay != null) {
                if (milkyWayTex != 0) GL11.glDeleteTextures(milkyWayTex);
                milkyWayTex = uploadTexture2D(data.milkyWay, true);
                hasMilkyWayTex = (milkyWayTex != 0);
            }
            System.out.println("[OptimShader] Uploaded End Milky Way (belt=" + hasMwBelt + ", fallback4k=" + hasMilkyWayTex + ")");
        } finally {
            data.freeAll();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArr);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void uploadNextHeavySlice() {
        PreloadedHeavyAssets data = activeUpload;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE12);
        int prev3D  = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        int prev2D  = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevArr = GL11.glGetInteger(GL30.GL_TEXTURE_BINDING_2D_ARRAY);
        try {
            switch (uploadStage) {
                case 0 -> {
                    if (data.noiseVol != null) {
                        volNoiseTex = uploadVolume3D(data.noiseVol, NOISE_N, NOISE_N, NOISE_N, GL11.GL_REPEAT);
                        MemoryUtil.memFree(data.noiseVol); data.noiseVol = null;
                    }
                    if (data.carinaVol != null) {
                        volCarinaTex = uploadVolume3D(data.carinaVol, CARINA_W, CARINA_H, CARINA_D, GL12.GL_CLAMP_TO_EDGE);
                        MemoryUtil.memFree(data.carinaVol); data.carinaVol = null;
                    } else {
                        ByteBuffer fb = MemoryUtil.memAlloc(4);
                        try { fb.put((byte) 0).put((byte) 0).put((byte) 0).put((byte) 0).flip(); volCarinaTex = uploadVolume3D(fb, 1, 1, 1, GL12.GL_CLAMP_TO_EDGE); }
                        finally { MemoryUtil.memFree(fb); }
                    }
                    uploadStage = 3;
                }
                case 3 -> {
                    if (data.cliffsWide != null) {
                        if (cliffsWideTex != 0) GL11.glDeleteTextures(cliffsWideTex);
                        cliffsWideTex = uploadTexture2D(data.cliffsWide, false); hasCliffsWide = true;
                        data.cliffsWide.free(); data.cliffsWide = null;
                    }
                    if (data.cliffsCore != null) {
                        if (cliffsCoreTex != 0) GL11.glDeleteTextures(cliffsCoreTex);
                        cliffsCoreTex = uploadTexture2D(data.cliffsCore, false); hasCliffsCore = true;
                        data.cliffsCore.free(); data.cliffsCore = null;
                    }
                    if (data.carinaDetail != null) {
                        if (carinaDetailTex != 0) GL11.glDeleteTextures(carinaDetailTex);
                        carinaDetailTex = uploadTexture2D(data.carinaDetail, false); hasCarinaDetail = true;
                        data.carinaDetail.free(); data.carinaDetail = null;
                    }
                    uploadStage = 4;
                }
                case 4 -> {
                    if (data.mysticWide != null) {
                        if (mysticWideTex != 0) GL11.glDeleteTextures(mysticWideTex);
                        mysticWideTex = uploadTexture2D(data.mysticWide, false); hasMysticWide = true;
                        data.mysticWide.free(); data.mysticWide = null;
                    }
                    if (data.mysticDetail != null) {
                        if (mysticDetailTex != 0) GL11.glDeleteTextures(mysticDetailTex);
                        mysticDetailTex = uploadTexture2D(data.mysticDetail, false); hasMysticDetail = true;
                        data.mysticDetail.free(); data.mysticDetail = null;
                    }
                    if (data.gemDetail != null) {
                        if (gemDetailTex != 0) GL11.glDeleteTextures(gemDetailTex);
                        gemDetailTex = uploadTexture2D(data.gemDetail, false); hasGemDetail = true;
                        data.gemDetail.free(); data.gemDetail = null;
                    }
                    if (data.homunculusDetail != null) {
                        if (homunculusDetailTex != 0) GL11.glDeleteTextures(homunculusDetailTex);
                        homunculusDetailTex = uploadTexture2D(data.homunculusDetail, false); hasHomunculusDetail = true;
                        data.homunculusDetail.free(); data.homunculusDetail = null;
                    }
                    volumesReady = true;
                    uploadStage = 5;
                }
                default -> {
                    int end = Math.min(data.plates.size(), plateUploadCursor + PLATES_PER_FRAME);
                    for (int i = plateUploadCursor; i < end; i++) {
                        PreloadedPlateSpec p = data.plates.get(i);
                        int tex = uploadTexture2D(p.img, false);
                        if (tex != 0) {
                            manifestPlates.add(new ManifestPlate(tex, p.dx, p.dy, p.dz, p.spanX, p.spanY, p.roll, p.gain, p.occlude));
                        }
                        p.free();
                    }
                    plateUploadCursor = end;
                    if (plateUploadCursor >= data.plates.size()) {
                        data.freeAll();
                        activeUpload = null;
                        System.out.println("[OptimShader] Finished incremental End upload (" + manifestPlates.size() + " plates, RGBA8 Galactic Belt)");
                    }
                }
            }
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, prev3D);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev2D);
            GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, prevArr);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    private void loadInstancedStarVbo() {
        if (starsLoaded) return;
        starsLoaded = true;
        if (loadBinaryStarsDirect("/assets/optimshader/textures/end/end_stars.bin")) return;
        loadCsvStarsFallback("/assets/optimshader/textures/end/end_gaia_stars.csv");
    }

    private boolean loadBinaryStarsDirect(String path) {
        byte[] bytes;
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is == null) return false;
            bytes = is.readAllBytes();
        } catch (Exception e) {
            return false;
        }
        if (bytes.length < 8 || bytes[0] != 'S' || bytes[1] != 'T' || bytes[2] != 'A' || bytes[3] != 'R') return false;
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        bb.position(4);
        int rawCount = Math.min(bb.getInt(), (bytes.length - 8) / 16);
        if (rawCount <= 0) return false;

        float[] dirs = new float[rawCount * 3];
        byte[] colPack = new byte[rawCount * 4];
        byte[] secOf = new byte[rawCount];
        int[] secCounts = new int[NUM_SECTORS];
        float[] keptSpikes = new float[64 * 3];
        int keptSpikeCount = 0;
        final float minSpikeDot = 0.99905f;

        int valid = 0;
        for (int i = 0; i < rawCount; i++) {
            float dx = bb.getFloat(), dy = bb.getFloat(), dz = bb.getFloat();
            byte r = bb.get(), g = bb.get(), b = bb.get();
            int packed = bb.get() & 0xFF;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1e-5f) continue;
            dx /= len; dy /= len; dz /= len;

            if ((packed & 0x80) != 0) {
                boolean tooClose = false;
                for (int k = 0; k < keptSpikeCount; k++) {
                    int ko = k * 3;
                    if (dx * keptSpikes[ko] + dy * keptSpikes[ko + 1] + dz * keptSpikes[ko + 2] > minSpikeDot) {
                        tooClose = true;
                        break;
                    }
                }
                if (tooClose) {
                    packed &= 0x7F;
                } else if (keptSpikeCount < 64) {
                    int ko = keptSpikeCount++ * 3;
                    keptSpikes[ko] = dx; keptSpikes[ko + 1] = dy; keptSpikes[ko + 2] = dz;
                }
            }

            int sec = directionToSector(dx, dy, dz);
            int dOff = valid * 3;
            dirs[dOff] = dx; dirs[dOff + 1] = dy; dirs[dOff + 2] = dz;
            int cOff = valid * 4;
            colPack[cOff] = r; colPack[cOff + 1] = g; colPack[cOff + 2] = b; colPack[cOff + 3] = (byte) packed;
            secOf[valid] = (byte) sec;
            secCounts[sec]++;
            valid++;
        }
        if (valid == 0) return false;
        uploadFlatStarsToGpu(dirs, colPack, secOf, secCounts, valid);
        return true;
    }

    private void loadCsvStarsFallback(String path) {
        List<float[]> rows = new ArrayList<>(4096);
        try (InputStream is = EndSkyPass.class.getResourceAsStream(path)) {
            if (is == null) return;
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
        if (rows.isEmpty()) return;

        int n = rows.size();
        float[] dirs = new float[n * 3];
        byte[] colPack = new byte[n * 4];
        byte[] secOf = new byte[n];
        int[] secCounts = new int[NUM_SECTORS];
        for (int i = 0; i < n; i++) {
            float[] s = rows.get(i);
            dirs[i * 3] = s[0]; dirs[i * 3 + 1] = s[1]; dirs[i * 3 + 2] = s[2];
            colPack[i * 4] = toByte(s[3]); colPack[i * 4 + 1] = toByte(s[4]); colPack[i * 4 + 2] = toByte(s[5]);
            int mag7 = Math.max(0, Math.min(127, Math.round(s[6] * 127f)));
            colPack[i * 4 + 3] = (byte) (mag7 | (s[7] > 0.5f ? 0x80 : 0));
            int sec = directionToSector(s[0], s[1], s[2]);
            secOf[i] = (byte) sec;
            secCounts[sec]++;
        }
        uploadFlatStarsToGpu(dirs, colPack, secOf, secCounts, n);
    }

    private void uploadFlatStarsToGpu(float[] dirs, byte[] colPack, byte[] secOf, int[] secCounts, int valid) {
        int maxTboTexels = GL11.glGetInteger(GL31.GL_MAX_TEXTURE_BUFFER_SIZE);
        if (maxTboTexels > 0 && valid > maxTboTexels) {
            int minMagCut = 1;
            int kept = valid;
            while (kept > maxTboTexels && minMagCut < 127) {
                minMagCut += 4;
                kept = 0;
                for (int i = 0; i < valid; i++) {
                    int p = colPack[i * 4 + 3] & 0xFF;
                    if ((p & 0x80) != 0 || (p & 0x7F) >= minMagCut) kept++;
                }
            }
            Arrays.fill(secCounts, 0);
            int w = 0;
            for (int i = 0; i < valid && w < maxTboTexels; i++) {
                int p = colPack[i * 4 + 3] & 0xFF;
                if ((p & 0x80) != 0 || (p & 0x7F) >= minMagCut) {
                    dirs[w * 3] = dirs[i * 3]; dirs[w * 3 + 1] = dirs[i * 3 + 1]; dirs[w * 3 + 2] = dirs[i * 3 + 2];
                    colPack[w * 4] = colPack[i * 4]; colPack[w * 4 + 1] = colPack[i * 4 + 1];
                    colPack[w * 4 + 2] = colPack[i * 4 + 2]; colPack[w * 4 + 3] = colPack[i * 4 + 3];
                    secOf[w] = secOf[i];
                    secCounts[secOf[w] & 0xFF]++;
                    w++;
                }
            }
            valid = w;
            System.out.println("[OptimShader] Capped End stars to GPU GL_MAX_TEXTURE_BUFFER_SIZE=" + maxTboTexels + " (kept " + valid + " brightest)");
        }
        int[] baseCounts = new int[NUM_SECTORS];
        for (int i = 0; i < valid; i++) {
            int packed = colPack[i * 4 + 3] & 0xFF;
            if ((packed & 0x80) != 0 || (packed & 0x7F) >= 23) {
                baseCounts[secOf[i] & 0xFF]++;
            }
        }
        int cursor = 0;
        int[] writeBright = new int[NUM_SECTORS];
        int[] writeFaint  = new int[NUM_SECTORS];
        for (int s = 0; s < NUM_SECTORS; s++) {
            sectorFirstStar[s] = cursor;
            sectorStarCount[s] = secCounts[s];
            sectorBaseCount[s] = baseCounts[s];
            writeBright[s] = cursor;
            writeFaint[s]  = cursor + baseCounts[s];
            cursor += secCounts[s];
        }
        float[] sumX = new float[NUM_SECTORS], sumY = new float[NUM_SECTORS], sumZ = new float[NUM_SECTORS];
        FloatBuffer dirData = MemoryUtil.memAllocFloat(valid * 4);
        ByteBuffer colData = MemoryUtil.memAlloc(valid * 4);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE12);
        try {
            for (int i = 0; i < valid; i++) {
                int sec = secOf[i] & 0xFF;
                int cOff = i * 4;
                int packed = colPack[cOff + 3] & 0xFF;
                boolean isBaseVis = ((packed & 0x80) != 0) || ((packed & 0x7F) >= 23);
                int slot = isBaseVis ? (writeBright[sec]++) : (writeFaint[sec]++);
                int dOff = i * 3;
                float dx = dirs[dOff], dy = dirs[dOff + 1], dz = dirs[dOff + 2];
                sumX[sec] += dx; sumY[sec] += dy; sumZ[sec] += dz;
                float mag = (packed & 0x7F) * (1.0f / 127.0f);
                byte spkByte = ((packed & 0x80) != 0) ? (byte) 255 : (byte) 0;
                int fOff = slot * 4;
                dirData.put(fOff,     dx);
                dirData.put(fOff + 1, dy);
                dirData.put(fOff + 2, dz);
                dirData.put(fOff + 3, mag);
                colData.put(fOff,     colPack[cOff]);
                colData.put(fOff + 1, colPack[cOff + 1]);
                colData.put(fOff + 2, colPack[cOff + 2]);
                colData.put(fOff + 3, spkByte);
            }
            for (int sec = 0; sec < NUM_SECTORS; sec++) {
                if (secCounts[sec] <= 0) { sectorRadius[sec] = 0f; continue; }
                float len = (float) Math.sqrt(sumX[sec] * sumX[sec] + sumY[sec] * sumY[sec] + sumZ[sec] * sumZ[sec]);
                if (len < 1e-5f) {
                    sectorCenterX[sec] = 0f; sectorCenterY[sec] = 0f; sectorCenterZ[sec] = -1f; sectorRadius[sec] = 2f;
                } else {
                    sectorCenterX[sec] = sumX[sec] / len;
                    sectorCenterY[sec] = sumY[sec] / len;
                    sectorCenterZ[sec] = sumZ[sec] / len;
                }
            }
            float[] maxD2 = new float[NUM_SECTORS];
            for (int i = 0; i < valid; i++) {
                int sec = secOf[i] & 0xFF;
                int dOff = i * 3;
                float ddx = dirs[dOff] - sectorCenterX[sec];
                float ddy = dirs[dOff + 1] - sectorCenterY[sec];
                float ddz = dirs[dOff + 2] - sectorCenterZ[sec];
                float d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                if (d2 > maxD2[sec]) maxD2[sec] = d2;
            }
            for (int sec = 0; sec < NUM_SECTORS; sec++) {
                if (secCounts[sec] > 0 && sectorRadius[sec] == 0f) {
                    sectorRadius[sec] = (float) Math.sqrt(maxD2[sec]);
                }
            }
            dirData.position(0).limit(valid * 4);
            colData.position(0).limit(valid * 4);

            starDirVbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL31.GL_TEXTURE_BUFFER, starDirVbo);
            GL15.glBufferData(GL31.GL_TEXTURE_BUFFER, dirData, GL15.GL_STATIC_DRAW);
            starDirTboTex = GL11.glGenTextures();
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, starDirTboTex);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32F, starDirVbo);

            starColVbo = GL15.glGenBuffers();
            GL15.glBindBuffer(GL31.GL_TEXTURE_BUFFER, starColVbo);
            GL15.glBufferData(GL31.GL_TEXTURE_BUFFER, colData, GL15.GL_STATIC_DRAW);
            starColTboTex = GL11.glGenTextures();
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, starColTboTex);
            GL31.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL11.GL_RGBA8, starColVbo);

            System.out.printf("[OptimShader] Uploaded %d TBO-instanced End stars (%.2f MB VRAM, GL 3.2 Core)%n",
                valid, (valid * 20.0) / (1024.0 * 1024.0));
        } finally {
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, 0);
            GL15.glBindBuffer(GL31.GL_TEXTURE_BUFFER, 0);
            GL13.glActiveTexture(prevActive);
            MemoryUtil.memFree(dirData);
            MemoryUtil.memFree(colData);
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

    private static int uploadMwBeltArrayAtomic(DecodedImg[] strips) {
        int w0 = strips[0].w, h0 = strips[0].h;
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, tex);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL12.GL_TEXTURE_BASE_LEVEL, 0);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL30.GL_TEXTURE_2D_ARRAY, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
            GL12.glTexImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, GL11.GL_RGBA8, w0, h0, strips.length, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            for (int layer = 0; layer < strips.length; layer++) {
                GL12.glTexSubImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layer, w0, h0, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, strips[layer].pixels);
            }
        }
        GL30.glGenerateMipmap(GL30.GL_TEXTURE_2D_ARRAY);
        return tex;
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
        ByteBuffer fb = MemoryUtil.memAlloc(16);
        try {
            for (int i = 0; i < 16; i++) fb.put((byte) 0);
            fb.flip();
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                GL12.glTexImage3D(GL30.GL_TEXTURE_2D_ARRAY, 0, GL11.GL_RGBA8, 1, 1, 4, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, fb);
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

    private void setNormPlane(int idx, float nx, float ny, float nz) {
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        float inv = (len > 1e-5f) ? (1f / len) : 1f;
        planeNx[idx] = nx * inv;
        planeNy[idx] = ny * inv;
        planeNz[idx] = nz * inv;
    }

    private void buildViewFrustumPlanes(Matrix4f p) {
        setNormPlane(0, p.m03(),            p.m13(),            p.m23());
        setNormPlane(1, p.m03() + p.m00(),  p.m13() + p.m10(),  p.m23() + p.m20());
        setNormPlane(2, p.m03() - p.m00(),  p.m13() - p.m10(),  p.m23() - p.m20());
        setNormPlane(3, p.m03() + p.m01(),  p.m13() + p.m11(),  p.m23() + p.m21());
        setNormPlane(4, p.m03() - p.m01(),  p.m13() - p.m11(),  p.m23() - p.m21());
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

    public void render(FrameContext fc) {
        ensureBaseAndStreamHeavy();
        if (bgShader == null) return;

        Matrix4f projMat = fc.projMat;
        Matrix4f viewMat = fc.viewMat;
        long nowN = System.nanoTime();
        float fadeDt = (lastRenderNanos == 0L) ? 0.016f : Math.min((nowN - lastRenderNanos) * 1e-9f, 0.08f);
        lastRenderNanos = nowN;
        if (hasMwBelt || hasMilkyWayTex) beltFade = Math.min(1.0f, beltFade + fadeDt * 1.45f);
        if (volumesReady) volFade = Math.min(1.0f, volFade + fadeDt * 1.35f);

        float p11 = (float) Math.sqrt(projMat.m01() * projMat.m01() + projMat.m11() * projMat.m11() + projMat.m21() * projMat.m21());
        float tanHalfY = 1f / Math.max(p11, 1e-4f);
        float fovDeg = (float) Math.toDegrees(2.0 * Math.atan(tanHalfY));
        float zoomFactor = Math.max(0f, Math.min(1.5f, (70f - fovDeg) / 40f));
        buildViewFrustumPlanes(projMat);
        int visibleMask = volumesReady ? computeVisibleVolumeMask(viewMat) : 0;

        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        // PASS 1: Vacuum Space + 4-Strip Starless Galactic Belt
        GL13.glActiveTexture(GL13.GL_TEXTURE0); GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, mwBeltArrayTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL11.GL_TEXTURE_2D, milkyWayTex);

        bgShader.bind();
        bgShader.setUniformMatrix4f("uInvProj", fc.invProj);
        bgShader.setUniformMatrix4f("uInvViewMat", fc.invView);
        bgShader.setUniform1f("uZoomFactor", zoomFactor);
        bgShader.setUniform1f("uBeltFade", beltFade);
        bgShader.setUniform1i("uHasMwBelt", hasMwBelt ? 1 : 0);
        bgShader.setUniform1i("uHasMilkyWayTex", hasMilkyWayTex ? 1 : 0);
        bgShader.setUniform1i("uMwBelt", 0);
        bgShader.setUniform1i("uMilkyWayTex", 1);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        bgShader.unbind();

        // PASS 2: Manifest Plates (streamed 3/frame)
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
                p.fade = Math.min(1.0f, p.fade + fadeDt * 1.45f);
                if (!isUnitConeVisible(viewMat, p.dx, p.dy, p.dz, p.sinHalfRad)) continue;
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, p.texId);
                plateShader.setUniformMatrix4f("uPlateBasis", p.basis);
                plateShader.setUniform1f("uGain", p.gain * p.fade);
                plateShader.setUniform1f("uOcclude", p.occlude * p.fade);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, plateVertCount);
            }
            plateShader.unbind();
        }

        // PASS 3: Tier 1 Near-Field Carina OB1
        if (volumesReady && visibleMask != 0 && volNoiseTex != 0) {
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
            skyShader.setUniformMatrix4f("uInvProj", fc.invProj);
            skyShader.setUniformMatrix4f("uInvViewMat", fc.invView);
            skyShader.setUniform1f("uZoomFactor", zoomFactor);
            skyShader.setUniform1f("uVolFade", volFade);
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

        // PASS 4: 211K+ Instanced Gaia DR3 Stars
        if (starShader != null && starDirTboTex != 0 && starColTboTex != 0) {
            RenderSystem.enableBlend();
            RenderSystem.blendFunc(GL11.GL_ONE_MINUS_DST_COLOR, GL11.GL_ONE);
            starShader.bind();
            starShader.setUniformMatrix4f("uProjMat", projMat);
            starShader.setUniformMatrix4f("uViewMat", viewMat);
            starShader.setUniform1f("uViewportW", (float) Math.max(fc.viewport[2], 1));
            starShader.setUniform1f("uViewportH", (float) Math.max(fc.viewport[3], 1));
            starShader.setUniform1f("uZoomFactor", zoomFactor);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, cliffsWideTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, starDirTboTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, starColTboTex);
            starShader.setUniform1i("uCliffsWide", 0);
            starShader.setUniform1i("uStarDirBuf", 1);
            starShader.setUniform1i("uStarColBuf", 2);
            starShader.setUniform1i("uHasCliffsWide", (volumesReady && hasCliffsWide) ? 1 : 0);
            starShader.setUniform1f("uCliffsFade", volFade);
            boolean normalFov = (zoomFactor <= 0.01f);
            for (int sec = 0; sec < NUM_SECTORS; sec++) {
                int count = normalFov ? sectorBaseCount[sec] : sectorStarCount[sec];
                if (count <= 0) continue;
                if (isUnitConeVisible(viewMat, sectorCenterX[sec], sectorCenterY[sec], sectorCenterZ[sec], sectorRadius[sec])) {
                    starShader.setUniform1i("uFirstStar", sectorFirstStar[sec]);
                    GL31.glDrawArraysInstanced(GL11.GL_TRIANGLES, 0, 6, count);
                }
            }
            starShader.unbind();
            GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL31.GL_TEXTURE_BUFFER, 0);
        }

        RenderSystem.disableBlend();
        GL13.glActiveTexture(GL13.GL_TEXTURE2); GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1); GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE0); GL11.glBindTexture(GL30.GL_TEXTURE_2D_ARRAY, 0);
    }

    public void destroy() {
        destroyed = true;
        CompletableFuture<Void> bf = beltLoadFuture; beltLoadFuture = null;
        if (bf != null) { try { bf.join(); } catch (Exception ignored) {} }
        CompletableFuture<Void> f = heavyLoadFuture; heavyLoadFuture = null;
        if (f != null) { try { f.join(); } catch (Exception ignored) {} }
        ExecutorService pool = decodePool; decodePool = null;
        if (pool != null) pool.shutdownNow();
        PreloadedBeltAssets pb = readyBeltAssets; readyBeltAssets = null;
        if (pb != null) pb.freeAll();
        if (activeBeltUpload != null) { activeBeltUpload.freeAll(); activeBeltUpload = null; }
        PreloadedHeavyAssets pd = readyHeavyAssets; readyHeavyAssets = null;
        if (pd != null) pd.freeAll();
        if (activeUpload != null) { activeUpload.freeAll(); activeUpload = null; }

        if (bgShader != null) { bgShader.destroy(); bgShader = null; }
        if (plateShader != null) { plateShader.destroy(); plateShader = null; }
        if (skyShader != null) { skyShader.destroy(); skyShader = null; }
        if (starShader != null) { starShader.destroy(); starShader = null; }
        if (plateVao != 0) { GL30.glDeleteVertexArrays(plateVao); plateVao = 0; }
        if (plateVbo != 0) { GL15.glDeleteBuffers(plateVbo); plateVbo = 0; }
        if (starDirTboTex != 0) { GL11.glDeleteTextures(starDirTboTex); starDirTboTex = 0; }
        if (starColTboTex != 0) { GL11.glDeleteTextures(starColTboTex); starColTboTex = 0; }
        if (starDirVbo != 0)    { GL15.glDeleteBuffers(starDirVbo); starDirVbo = 0; }
        if (starColVbo != 0)    { GL15.glDeleteBuffers(starColVbo); starColVbo = 0; }
        int[] texIds = { volCarinaTex, volNoiseTex, cliffsWideTex, cliffsCoreTex, carinaDetailTex,
            mysticWideTex, mysticDetailTex, gemDetailTex, homunculusDetailTex, milkyWayTex, mwBeltArrayTex };
        for (int id : texIds) { if (id != 0) GL11.glDeleteTextures(id); }
        volCarinaTex = volNoiseTex = cliffsWideTex = cliffsCoreTex = carinaDetailTex = 0;
        mysticWideTex = mysticDetailTex = gemDetailTex = homunculusDetailTex = milkyWayTex = mwBeltArrayTex = 0;
        for (ManifestPlate p : manifestPlates) { if (p.texId != 0) GL11.glDeleteTextures(p.texId); }
        manifestPlates.clear();
    }
}