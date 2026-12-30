package com.optim.shader.render;

import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.fluid.FluidState;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.LightType;
import net.minecraft.world.chunk.ChunkSection;
import net.minecraft.world.chunk.WorldChunk;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

public final class WorldSurfaceMap {
    public static final int RES = 320;
    public static final float SPAN = (float) RES;
    private static final int HALF = RES / 2;
    private static final float UNLOADED = -2000.0f;
    private static final float DRY = -1000.0f;
    private static final int LOCAL_RAD = 20;
    private static final int CAVE_WATER_RAD = 56;
    private static final int[] CAM_OUTDOOR_OFFS = {
         0,  0, 36,
         2,  0, 16,
        -2,  0, 16,
         0,  2, 16,
         0, -2, 16
    };

    private int heightmapTex = 0;
    private int waterMapTex = 0;

    private final float[] hmGrid = new float[RES * RES * 4];
    private final float[] wmGrid = new float[RES * RES * 4];
    private final short[] mbGrid = new short[RES * RES];
    private FloatBuffer uploadHmBuf = null;
    private FloatBuffer uploadWmBuf = null;

    private ClientWorld lastWorld = null;
    private int startX = Integer.MIN_VALUE;
    private int startZ = Integer.MIN_VALUE;
    private float centerX = Float.NaN;
    private float centerZ = Float.NaN;
    private int lastSnapY = Integer.MIN_VALUE;
    private int lastCaveSnapY = Integer.MIN_VALUE;
    private long lastMoveNanos = 0L;
    private int originTexX = 0;
    private int originTexZ = 0;
    private int biomeCacheCx = Integer.MIN_VALUE;
    private int biomeCacheCz = Integer.MIN_VALUE;
    private final byte[] biomeRainCache = new byte[16];
    private final short[] biomeRainCacheY = new short[16];

    private boolean hadUnloaded = false;
    private boolean lastNeedBlockLight = false;
    private boolean lastScanWater = false;
    private long lastUpdateNanos = 0L;
    private long lastLocalNanos = 0L;
    private long lastFullNanos = 0L;
    private int revision = 0;
    private float maxOccY = 322.0f;
    private float maxMbY = 322.0f;

    private final BlockPos.Mutable mutablePos = new BlockPos.Mutable();

    public void ensureInit() {
        if (heightmapTex != 0) return;
        uploadHmBuf = MemoryUtil.memAllocFloat(RES * RES * 4);
        uploadWmBuf = MemoryUtil.memAllocFloat(RES * RES * 4);
        heightmapTex = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_FLOAT, RES, RES, GL11.GL_NEAREST, GL11.GL_REPEAT);
        waterMapTex  = GlUtils.createTex2D(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_FLOAT, RES, RES, GL11.GL_NEAREST, GL11.GL_REPEAT);
    }

    private static int getLoadedLimitBlocks() {
        MinecraftClient mc = MinecraftClient.getInstance();
        int viewDist = (mc != null && mc.options != null) ? mc.options.getViewDistance().getValue() : 10;
        return Math.min(HALF, Math.max(16, viewDist * 16));
    }

    private static WorldChunk getLoadedNonEmptyChunk(ClientWorld world, int cx, int cz) {
        WorldChunk c = world.getChunkManager().getWorldChunk(cx, cz);
        return (c != null && !c.isEmpty()) ? c : null;
    }

    private static int computeCaveWaterSecMask(WorldChunk chunk, int bottomSec, int caveMinSec, int caveMaxSec) {
        ChunkSection[] secs = chunk.getSectionArray();
        int mask = 0;
        int lo = Math.max(0, caveMinSec - bottomSec);
        int hi = Math.min(secs.length - 1, caveMaxSec - bottomSec);
        for (int i = lo; i <= hi; i++) {
            ChunkSection s = secs[i];
            if (s != null && !s.isEmpty() && s.hasAny(st -> st.getFluidState().isIn(FluidTags.WATER))) {
                mask |= (1 << (i - lo));
            }
        }
        return mask;
    }

    private float sampleBiomeRainCached(WorldChunk chunk, int wx, int wz, int lx, int lz, int rainY) {
        int cx = wx >> 4;
        int cz = wz >> 4;
        if (cx != biomeCacheCx || cz != biomeCacheCz) {
            biomeCacheCx = cx;
            biomeCacheCz = cz;
            java.util.Arrays.fill(biomeRainCache, (byte) 0);
        }
        int q = ((lz >> 2) << 2) | (lx >> 2);
        byte cached = biomeRainCache[q];
        if (cached != 0 && Math.abs(rainY - biomeRainCacheY[q]) <= 3) {
            return (cached == 2) ? 1.0f : 0.0f;
        }
        net.minecraft.world.biome.Biome biome = chunk.getBiomeForNoiseGen(lx >> 2, rainY >> 2, lz >> 2).value();
        boolean isRain = false;
        if (biome.hasPrecipitation()) {
            mutablePos.set(wx, rainY, wz);
            isRain = (biome.getPrecipitation(mutablePos) == net.minecraft.world.biome.Biome.Precipitation.RAIN);
        }
        biomeRainCache[q] = (byte) (isRain ? 2 : 1);
        biomeRainCacheY[q] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, rainY));
        return isRain ? 1.0f : 0.0f;
    }

    private boolean sampleColumn(
            ClientWorld world, WorldChunk chunk, int wx, int wz,
            int seaLevel, int bottomY, int bottomSec, int snapY,
            boolean needBlockLight, boolean scanWater,
            int caveWaterMask, int caveMinSec, int caveMaxSec, int caveMinY, int caveMaxY,
            int tx, int tz) {
        int hDst = (tz * RES + tx) * 4;
        int wDst = (tz * RES + tx) * 4;

        float solidTopY = (float) bottomY;
        float occTopY = DRY;
        float surfaceTag = 0.0f;
        float waterTopY = DRY;
        float waterBotY = DRY;
        boolean hitFluid = false;
        int waterTopBlockY = Integer.MIN_VALUE;

        int lx = wx & 15;
        int lz = wz & 15;
        int mb = chunk.sampleHeightmap(Heightmap.Type.MOTION_BLOCKING, lx, lz);
        if (mb < bottomY) {
            return writeUnloaded(tx, tz);
        }
        mbGrid[tz * RES + tx] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mb));
        float rainTopY = (float) (mb + 1);
        float biomeRain = sampleBiomeRainCached(chunk, wx, wz, lx, lz, Math.max(bottomY, mb + 1));
        {
            ChunkSection[] colSecs = chunk.getSectionArray();
            int y = Math.max(bottomY, mb);
            for (int step = 0; step < 128 && y >= bottomY; step++) {
                int sIdx = (y >> 4) - bottomSec;
                if (sIdx >= colSecs.length) {
                    y--;
                    continue;
                }
                if (sIdx < 0) break;
                ChunkSection cs = colSecs[sIdx];
                if (cs == null || cs.isEmpty()) {
                    int nextY = ((y >> 4) << 4) - 1;
                    step += (y - nextY) - 1;
                    y = nextY;
                    continue;
                }
                BlockState bs = cs.getBlockState(lx, y & 15, lz);
                if (bs.isAir()) {
                    y--;
                    continue;
                }
                FluidState fs = bs.getFluidState();
                if (!fs.isEmpty()) {
                    solidTopY = (float) y + 0.20f;
                    if (occTopY < -500.0f) occTopY = solidTopY;
                    hitFluid = true;
                    if (fs.isIn(FluidTags.WATER)) {
                        surfaceTag = 2.0f;
                        waterTopY = (float) y + (fs.isStill() ? fs.getHeight() : Math.max(fs.getHeight(), 0.96f));
                        waterTopBlockY = y;
                    } else {
                        surfaceTag = 0.0f;
                    }
                    break;
                }
                boolean leaves = bs.isIn(BlockTags.LEAVES);
                boolean logs = bs.isIn(BlockTags.LOGS);
                boolean opaque = bs.isOpaque();
                if (occTopY < -500.0f && (opaque || leaves || logs)) {
                    occTopY = (float) (y + 1);
                    surfaceTag = leaves ? 1.0f : 0.0f;
                }
                if (leaves || logs || !opaque) {
                    y--;
                } else {
                    solidTopY = (float) (y + 1);
                    break;
                }
            }
            if (!hitFluid && occTopY < -500.0f) occTopY = solidTopY;

            // Nearby underground cave lake / overhang pool scan (zero cost when section has no water)
            boolean underSolidRoof = (!hitFluid && solidTopY > bottomY + 1.0f && snapY < (int) solidTopY - 1);
            boolean belowSurfaceWater = false;
            if (scanWater && waterTopBlockY != Integer.MIN_VALUE) {
                int by0 = waterTopBlockY - 1;
                int minScanY0 = Math.max(bottomY, waterTopBlockY - 48);
                while (by0 >= minScanY0) {
                    int bIdx = (by0 >> 4) - bottomSec;
                    if (bIdx < 0 || bIdx >= colSecs.length) break;
                    ChunkSection bcs = colSecs[bIdx];
                    if (bcs == null || bcs.isEmpty() || !bcs.getBlockState(lx, by0 & 15, lz).getFluidState().isIn(FluidTags.WATER)) break;
                    by0--;
                }
                waterBotY = (by0 < minScanY0 && minScanY0 > bottomY) ? (float) bottomY : (float) (by0 + 1);
                belowSurfaceWater = (waterBotY > bottomY && snapY < (int) waterBotY - 1);
            }
            if (scanWater && caveWaterMask != 0 && (waterTopBlockY == Integer.MIN_VALUE || underSolidRoof || belowSurfaceWater)) {
                int effMaxY = underSolidRoof
                    ? Math.min(caveMaxY, (int) solidTopY - 2)
                    : (belowSurfaceWater ? Math.min(caveMaxY, (int) waterBotY - 2) : caveMaxY);
                if (effMaxY >= caveMinY) {
                    ChunkSection[] secs = chunk.getSectionArray();
                    int lo = Math.max(0, caveMinSec - bottomSec);
                    int hi = Math.min(secs.length - 1, Math.min(caveMaxSec, effMaxY >> 4) - bottomSec);
                    int foundCaveY = Integer.MIN_VALUE;
                    float foundCaveTop = DRY;
                    for (int si = hi; si >= lo && foundCaveY == Integer.MIN_VALUE; si--) {
                        if ((caveWaterMask & (1 << (si - lo))) == 0) continue;
                        ChunkSection sec = secs[si];
                        int secBaseY = (bottomSec + si) << 4;
                        int lyHi = Math.min(15, effMaxY - secBaseY);
                        int lyLo = Math.max(0, caveMinY - secBaseY);
                        for (int ly = lyHi; ly >= lyLo; ly--) {
                            FluidState fsC = sec.getBlockState(lx, ly, lz).getFluidState();
                            if (fsC.isIn(FluidTags.WATER)) {
                                foundCaveY = secBaseY + ly;
                                foundCaveTop = (float) foundCaveY + (fsC.isStill() ? fsC.getHeight() : Math.max(fsC.getHeight(), 0.96f));
                                break;
                            }
                        }
                    }
                    if (foundCaveY != Integer.MIN_VALUE) {
                        waterTopY = foundCaveTop;
                        waterTopBlockY = foundCaveY;
                        waterBotY = DRY;
                    }
                }
            }

            if (scanWater && waterTopBlockY == Integer.MIN_VALUE && mb >= seaLevel - 1) {
                mutablePos.set(wx, seaLevel - 1, wz);
                FluidState fsSea = chunk.getFluidState(mutablePos);
                if (fsSea.isIn(FluidTags.WATER)) {
                    waterTopY = (float) (seaLevel - 1) + (fsSea.isStill() ? fsSea.getHeight() : Math.max(fsSea.getHeight(), 0.96f));
                    waterTopBlockY = seaLevel - 1;
                }
            }
            if (scanWater && waterTopBlockY != Integer.MIN_VALUE && waterBotY <= -500.0f) {
                int by = waterTopBlockY - 1;
                int minScanY = Math.max(bottomY, waterTopBlockY - 48);
                while (by >= minScanY) {
                    int bIdx = (by >> 4) - bottomSec;
                    if (bIdx < 0 || bIdx >= colSecs.length) break;
                    ChunkSection bcs = colSecs[bIdx];
                    if (bcs == null || bcs.isEmpty() || !bcs.getBlockState(lx, by & 15, lz).getFluidState().isIn(FluidTags.WATER)) break;
                    by--;
                }
                waterBotY = (by < minScanY && minScanY > bottomY) ? (float) bottomY : (float) (by + 1);
            }
        }

        float blNorm = 0.0f;
        if (needBlockLight && !hitFluid) {
            mutablePos.set(wx, (int) solidTopY, wz);
            blNorm = world.getLightLevel(LightType.BLOCK, mutablePos) * (1.0f / 15.0f);
        }

        boolean hmChanged = (hmGrid[hDst] != solidTopY) || (hmGrid[hDst + 1] != blNorm)
            || (hmGrid[hDst + 2] != occTopY) || (hmGrid[hDst + 3] != surfaceTag);
        boolean wmChanged = (wmGrid[wDst] != waterTopY) || (wmGrid[wDst + 1] != waterBotY)
            || (wmGrid[wDst + 2] != rainTopY) || (wmGrid[wDst + 3] != biomeRain);

        hmGrid[hDst]     = solidTopY;
        hmGrid[hDst + 1] = blNorm;
        hmGrid[hDst + 2] = occTopY;
        hmGrid[hDst + 3] = surfaceTag;
        wmGrid[wDst]     = waterTopY;
        wmGrid[wDst + 1] = waterBotY;
        wmGrid[wDst + 2] = rainTopY;
        wmGrid[wDst + 3] = biomeRain;
        return hmChanged || wmChanged;
    }

    private boolean writeUnloaded(int tx, int tz) {
        int hDst = (tz * RES + tx) * 4;
        int wDst = (tz * RES + tx) * 4;
        boolean changed = (hmGrid[hDst] != UNLOADED) || (wmGrid[wDst] != UNLOADED);
        hmGrid[hDst] = UNLOADED; hmGrid[hDst + 1] = 0.0f; hmGrid[hDst + 2] = UNLOADED; hmGrid[hDst + 3] = 0.0f;
        wmGrid[wDst] = UNLOADED; wmGrid[wDst + 1] = UNLOADED; wmGrid[wDst + 2] = UNLOADED; wmGrid[wDst + 3] = 0.0f;
        mbGrid[tz * RES + tx] = (short) -2000;
        return changed;
    }

    private boolean scanWorldRect(
            ClientWorld world, int wx0, int wz0, int w, int h,
            int snapX, int snapY, int snapZ, int loadedLimit,
            int seaLevel, int bottomY, boolean needBlockLight, boolean scanWater,
            boolean[] outAnyUnloaded) {
        boolean anyChanged = false;
        int cachedCx = Integer.MIN_VALUE, cachedCz = Integer.MIN_VALUE;
        WorldChunk cachedChunk = null;
        int cachedCaveMask = 0;

        int bottomSec = world.getBottomSectionCoord();
        int caveMinY = Math.max(bottomY, snapY - 32);
        int caveMaxY = Math.min(world.getTopY() - 1, snapY + 16);
        int caveMinSec = caveMinY >> 4;
        int caveMaxSec = caveMaxY >> 4;

        for (int dz = 0; dz < h; dz++) {
            int wz = wz0 + dz;
            int cz = wz >> 4;
            int tz = Math.floorMod(wz, RES);
            boolean zInRange = Math.abs(wz - snapZ) <= loadedLimit;
            boolean zInCave  = scanWater && Math.abs(wz - snapZ) <= CAVE_WATER_RAD;
            for (int dx = 0; dx < w; dx++) {
                int wx = wx0 + dx;
                int cx = wx >> 4;
                int tx = Math.floorMod(wx, RES);
                if (cx != cachedCx || cz != cachedCz) {
                    cachedCx = cx; cachedCz = cz;
                    cachedChunk = getLoadedNonEmptyChunk(world, cx, cz);
                    cachedCaveMask = (cachedChunk != null && scanWater
                        && Math.abs(((cx << 4) + 8) - snapX) <= CAVE_WATER_RAD + 16
                        && Math.abs(((cz << 4) + 8) - snapZ) <= CAVE_WATER_RAD + 16)
                        ? computeCaveWaterSecMask(cachedChunk, bottomSec, caveMinSec, caveMaxSec)
                        : 0;
                }
                if (cachedChunk != null) {
                    int colMask = (zInCave && Math.abs(wx - snapX) <= CAVE_WATER_RAD) ? cachedCaveMask : 0;
                    if (sampleColumn(world, cachedChunk, wx, wz, seaLevel, bottomY, bottomSec, snapY,
                            needBlockLight, scanWater, colMask, caveMinSec, caveMaxSec, caveMinY, caveMaxY, tx, tz)) {
                        anyChanged = true;
                    }
                    if (hmGrid[(tz * RES + tx) * 4] <= -1500.0f && zInRange && Math.abs(wx - snapX) <= loadedLimit) {
                        outAnyUnloaded[0] = true;
                    }
                } else {
                    if (writeUnloaded(tx, tz)) anyChanged = true;
                    if (zInRange && Math.abs(wx - snapX) <= loadedLimit) {
                        outAnyUnloaded[0] = true;
                    }
                }
            }
        }
        return anyChanged;
    }

    private void uploadSubRectBound(int rx0, int rz0, int rw, int rh) {
        if (rw <= 0 || rh <= 0) return;
        uploadHmBuf.clear();
        uploadWmBuf.clear();
        if (rx0 == 0 && rw == RES) {
            uploadHmBuf.put(hmGrid, rz0 * RES * 4, rh * RES * 4);
            uploadWmBuf.put(wmGrid, rz0 * RES * 4, rh * RES * 4);
        } else {
            for (int row = 0; row < rh; row++) {
                int base = (rz0 + row) * RES + rx0;
                uploadHmBuf.put(hmGrid, base * 4, rw * 4);
                uploadWmBuf.put(wmGrid, base * 4, rw * 4);
            }
        }
        uploadHmBuf.flip();
        uploadWmBuf.flip();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, heightmapTex);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, rx0, rz0, rw, rh, GL11.GL_RGBA, GL11.GL_FLOAT, uploadHmBuf);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterMapTex);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, rx0, rz0, rw, rh, GL11.GL_RGBA, GL11.GL_FLOAT, uploadWmBuf);
    }

    private void uploadWrappedRectBound(int wx0, int wz0, int w, int h) {
        if (w <= 0 || h <= 0) return;
        int tx0 = Math.floorMod(wx0, RES);
        int tz0 = Math.floorMod(wz0, RES);
        int w1 = Math.min(w, RES - tx0);
        int w2 = w - w1;
        int h1 = Math.min(h, RES - tz0);
        int h2 = h - h1;
        uploadSubRectBound(tx0, tz0, w1, h1);
        if (w2 > 0) uploadSubRectBound(0, tz0, w2, h1);
        if (h2 > 0) uploadSubRectBound(tx0, 0, w1, h2);
        if (w2 > 0 && h2 > 0) uploadSubRectBound(0, 0, w2, h2);
    }

    private boolean refreshCaveWaterNearBound(
            ClientWorld world, int snapX, int snapY, int snapZ,
            int oldSnapX, int oldSnapY, int oldSnapZ,
            int seaLevel, int bottomY, boolean needBlockLight) {
        boolean skipPrevBox = (oldSnapY == snapY && oldSnapX != Integer.MIN_VALUE);
        int minWx = Math.max(startX, snapX - CAVE_WATER_RAD);
        int maxWx = Math.min(startX + RES - 1, snapX + CAVE_WATER_RAD);
        int minWz = Math.max(startZ, snapZ - CAVE_WATER_RAD);
        int maxWz = Math.min(startZ + RES - 1, snapZ + CAVE_WATER_RAD);
        if (minWx > maxWx || minWz > maxWz) return false;

        int bottomSec = world.getBottomSectionCoord();
        int caveMinY = Math.max(bottomY, snapY - 32);
        int caveMaxY = Math.min(world.getTopY() - 1, snapY + 16);
        int caveMinSec = caveMinY >> 4;
        int caveMaxSec = caveMaxY >> 4;

        int cx0 = minWx >> 4, cx1 = maxWx >> 4;
        int cz0 = minWz >> 4, cz1 = maxWz >> 4;
        boolean anyChanged = false;
        for (int cz = cz0; cz <= cz1; cz++) {
            int cWz0 = Math.max(minWz, cz << 4);
            int cWz1 = Math.min(maxWz, (cz << 4) + 15);
            for (int cx = cx0; cx <= cx1; cx++) {
                WorldChunk chunk = getLoadedNonEmptyChunk(world, cx, cz);
                if (chunk == null) continue;
                int cMask = computeCaveWaterSecMask(chunk, bottomSec, caveMinSec, caveMaxSec);
                if (cMask == 0) continue;
                int cWx0 = Math.max(minWx, cx << 4);
                int cWx1 = Math.min(maxWx, (cx << 4) + 15);
                boolean chunkChanged = false;
                for (int wz = cWz0; wz <= cWz1; wz++) {
                    int tz = Math.floorMod(wz, RES);
                    boolean zInPrev = skipPrevBox && Math.abs(wz - oldSnapZ) <= CAVE_WATER_RAD;
                    for (int wx = cWx0; wx <= cWx1; wx++) {
                        if (zInPrev && Math.abs(wx - oldSnapX) <= CAVE_WATER_RAD) continue;
                        int tx = Math.floorMod(wx, RES);
                        int cIdx = tz * RES + tx;
                        if (hmGrid[cIdx * 4 + 3] > 1.5f) {
                            float prevSolid = hmGrid[cIdx * 4];
                            float prevWTop = wmGrid[cIdx * 4];
                            float prevWBot = wmGrid[cIdx * 4 + 1];
                            if (prevWTop >= prevSolid + 0.50f && prevWTop <= prevSolid + 0.90f
                                    && (prevWBot <= bottomY || snapY >= (int) prevWBot - 1)) {
                                continue;
                            }
                        }
                        if (sampleColumn(world, chunk, wx, wz, seaLevel, bottomY, bottomSec, snapY,
                                needBlockLight, true, cMask, caveMinSec, caveMaxSec, caveMinY, caveMaxY, tx, tz)) {
                            chunkChanged = true;
                        }
                    }
                }
                if (chunkChanged) {
                    uploadWrappedRectBound(cWx0, cWz0, cWx1 - cWx0 + 1, cWz1 - cWz0 + 1);
                    anyChanged = true;
                }
            }
        }
        return anyChanged;
    }

    private void uploadWrappedRect(int wx0, int wz0, int w, int h) {
        if (w <= 0 || h <= 0) return;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
            uploadWrappedRectBound(wx0, wz0, w, h);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
        }
    }

    public void updateIfNeeded(ClientWorld world, float camX, float camY, float camZ, boolean needBlockLight, boolean scanWater) {
        if (world == null) return;
        ensureInit();

        long now = System.nanoTime();
        int snapX = (int) Math.floor(camX);
        int snapY = (int) Math.floor(camY);
        int snapZ = (int) Math.floor(camZ);
        boolean worldChanged = (world != lastWorld) || Float.isNaN(centerX);
        boolean moved = false;
        if (!worldChanged) {
            float dx = snapX - centerX;
            float dz = snapZ - centerZ;
            float d2 = dx * dx + dz * dz;
            moved = (d2 >= 1600.0f) || (d2 >= 256.0f && (now - lastMoveNanos) >= 180_000_000L);
        }
        boolean modeUpgrade    = !worldChanged && ((needBlockLight && !lastNeedBlockLight) || (scanWater && !lastScanWater));
        boolean verticalShift  = !worldChanged && scanWater && lastCaveSnapY != Integer.MIN_VALUE && Math.abs(snapY - lastCaveSnapY) >= 8;
        boolean retryUnloaded  = !worldChanged && hadUnloaded && (now - lastUpdateNanos) > 250_000_000L;
        MinecraftClient mcW = MinecraftClient.getInstance();
        boolean paused = (mcW != null && mcW.isPaused());
        boolean fullRefresh    = !worldChanged && !paused && (now - lastFullNanos) > 24_000_000_000L;
        boolean localRefresh   = !worldChanged && !paused && !moved && !modeUpgrade && !verticalShift && !retryUnloaded && !fullRefresh
            && (now - lastLocalNanos) > 900_000_000L;
        if (!worldChanged && !moved && !modeUpgrade && !verticalShift && !retryUnloaded && !fullRefresh && !localRefresh) return;

        int seaLevel = world.getSeaLevel();
        int bottomY = world.getBottomY();
        int loadedLimit = getLoadedLimitBlocks();
        boolean[] unloadedFlag = new boolean[1];

        if (verticalShift && !moved && !worldChanged && !modeUpgrade && !fullRefresh) {
            lastSnapY = snapY;
            lastCaveSnapY = snapY;
            lastLocalNanos = now;
            int prevActiveV = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE9);
            int prevTex9V = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                if (refreshCaveWaterNearBound(world, snapX, snapY, snapZ, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, seaLevel, bottomY, needBlockLight)) {
                    markRevised();
                }
            } finally {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9V);
                GL13.glActiveTexture(prevActiveV);
            }
            return;
        }
        if (localRefresh) {
            lastLocalNanos = now;
            int wx0 = Math.max(startX, snapX - LOCAL_RAD);
            int wz0 = Math.max(startZ, snapZ - LOCAL_RAD);
            int wx1 = Math.min(startX + RES - 1, snapX + LOCAL_RAD);
            int wz1 = Math.min(startZ + RES - 1, snapZ + LOCAL_RAD);
            int rw = wx1 - wx0 + 1;
            int rh = wz1 - wz0 + 1;
            if (rw <= 0 || rh <= 0) return;
            if (scanWorldRect(world, wx0, wz0, rw, rh, snapX, snapY, snapZ, loadedLimit, seaLevel, bottomY, needBlockLight, scanWater, unloadedFlag)) {
                uploadWrappedRect(wx0, wz0, rw, rh);
                markRevised();
            }
            if (unloadedFlag[0]) hadUnloaded = true;
            return;
        }

        if (retryUnloaded && !moved && !worldChanged && !modeUpgrade && !fullRefresh) {
            lastUpdateNanos = now;
            boolean stillUnloaded = false;
            int minWx = Math.max(startX, snapX - loadedLimit);
            int maxWx = Math.min(startX + RES - 1, snapX + loadedLimit);
            int minWz = Math.max(startZ, snapZ - loadedLimit);
            int maxWz = Math.min(startZ + RES - 1, snapZ + loadedLimit);

            int cx0 = minWx >> 4, cx1 = maxWx >> 4;
            int cz0 = minWz >> 4, cz1 = maxWz >> 4;
            int bottomSec = world.getBottomSectionCoord();
            int caveMinY = Math.max(bottomY, snapY - 32);
            int caveMaxY = Math.min(world.getTopY() - 1, snapY + 16);
            int caveMinSec = caveMinY >> 4;
            int caveMaxSec = caveMaxY >> 4;

            int prevActive = -1, prevTex9 = 0;
            GlUnpackGuard guard = null;
            boolean anyUploaded = false;
            int scannedChunks = 0;
            try {
                outerRetry:
                for (int cz = cz0; cz <= cz1; cz++) {
                    int cWz0 = Math.max(minWz, cz << 4);
                    int cWz1 = Math.min(maxWz, (cz << 4) + 15);
                    int probeTz0 = Math.floorMod(cWz0, RES);
                    int probeTz1 = Math.floorMod(cWz1, RES);
                    for (int cx = cx0; cx <= cx1; cx++) {
                        int cWx0 = Math.max(minWx, cx << 4);
                        int cWx1 = Math.min(maxWx, (cx << 4) + 15);
                        int probeTx0 = Math.floorMod(cWx0, RES);
                        int probeTx1 = Math.floorMod(cWx1, RES);
                        int probeTxM = Math.floorMod((cWx0 + cWx1) >> 1, RES);
                        int probeTzM = Math.floorMod((cWz0 + cWz1) >> 1, RES);
                        if (hmGrid[(probeTz0 * RES + probeTx0) * 4] > -1500.0f
                                && hmGrid[(probeTz0 * RES + probeTx1) * 4] > -1500.0f
                                && hmGrid[(probeTz1 * RES + probeTx0) * 4] > -1500.0f
                                && hmGrid[(probeTz1 * RES + probeTx1) * 4] > -1500.0f
                                && hmGrid[(probeTzM * RES + probeTxM) * 4] > -1500.0f) {
                            continue;
                        }
                        WorldChunk chunk = getLoadedNonEmptyChunk(world, cx, cz);
                        if (chunk == null) {
                            stillUnloaded = true;
                            continue;
                        }
                        int cMask = (scanWater
                            && Math.abs(((cx << 4) + 8) - snapX) <= CAVE_WATER_RAD + 16
                            && Math.abs(((cz << 4) + 8) - snapZ) <= CAVE_WATER_RAD + 16)
                            ? computeCaveWaterSecMask(chunk, bottomSec, caveMinSec, caveMaxSec)
                            : 0;
                        int rw = cWx1 - cWx0 + 1;
                        int rh = cWz1 - cWz0 + 1;
                        for (int wz = cWz0; wz <= cWz1; wz++) {
                            int tz = Math.floorMod(wz, RES);
                            for (int wx = cWx0; wx <= cWx1; wx++) {
                                int tx = Math.floorMod(wx, RES);
                                sampleColumn(world, chunk, wx, wz, seaLevel, bottomY, bottomSec, snapY,
                                    needBlockLight, scanWater, cMask, caveMinSec, caveMaxSec, caveMinY, caveMaxY,
                                    tx, tz);
                                if (hmGrid[(tz * RES + tx) * 4] <= -1500.0f) {
                                    stillUnloaded = true;
                                }
                            }
                        }
                        if (guard == null) {
                            prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
                            GL13.glActiveTexture(GL13.GL_TEXTURE9);
                            prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                            guard = new GlUnpackGuard(4);
                        }
                        uploadWrappedRectBound(cWx0, cWz0, rw, rh);
                        anyUploaded = true;
                        if (++scannedChunks >= 8) {
                            stillUnloaded = true;
                            break outerRetry;
                        }
                    }
                }
            } finally {
                if (guard != null) {
                    guard.close();
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
                    GL13.glActiveTexture(prevActive);
                }
            }
            hadUnloaded = stillUnloaded;
            if (stillUnloaded && anyUploaded) lastUpdateNanos = now - 150_000_000L;
            if (anyUploaded) markRevised();
            return;
        }

        int newStartX = snapX - HALF;
        int newStartZ = snapZ - HALF;
        int shiftX = (worldChanged || startX == Integer.MIN_VALUE) ? RES : (newStartX - startX);
        int shiftZ = (worldChanged || startZ == Integer.MIN_VALUE) ? RES : (newStartZ - startZ);
        boolean doIncremental = !worldChanged && !modeUpgrade && !fullRefresh
            && Math.abs(shiftX) < RES && Math.abs(shiftZ) < RES;

        int oldStartX = startX;
        int oldStartZ = startZ;
        int oldSnapX = (oldStartX == Integer.MIN_VALUE) ? Integer.MIN_VALUE : (oldStartX + HALF);
        int oldSnapZ = (oldStartZ == Integer.MIN_VALUE) ? Integer.MIN_VALUE : (oldStartZ + HALF);
        int oldCaveSnapY = lastCaveSnapY;
        if (worldChanged) {
            biomeCacheCx = Integer.MIN_VALUE;
            oldCaveSnapY = Integer.MIN_VALUE;
        }

        lastWorld = world;
        startX = newStartX;
        startZ = newStartZ;
        centerX = (float) (newStartX + HALF);
        centerZ = (float) (newStartZ + HALF);
        lastSnapY = snapY;
        originTexX = Math.floorMod(newStartX, RES);
        originTexZ = Math.floorMod(newStartZ, RES);
        lastUpdateNanos = now;
        lastLocalNanos = now;
        lastMoveNanos = now;
        lastNeedBlockLight = needBlockLight;
        lastScanWater = scanWater;

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE9);
        int prevTex9 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
            if (!doIncremental) {
                lastCaveSnapY = snapY;
                lastFullNanos = now;
                scanWorldRect(world, newStartX, newStartZ, RES, RES, snapX, snapY, snapZ, loadedLimit, seaLevel, bottomY, needBlockLight, scanWater, unloadedFlag);
                hadUnloaded = unloadedFlag[0];
                uploadSubRectBound(0, 0, RES, RES);
                markRevised();
                return;
            }

            if (shiftX != 0) {
                int xW = Math.abs(shiftX);
                int x0 = (shiftX > 0) ? (oldStartX + RES) : newStartX;
                scanWorldRect(world, x0, newStartZ, xW, RES, snapX, snapY, snapZ, loadedLimit, seaLevel, bottomY, needBlockLight, scanWater, unloadedFlag);
                uploadWrappedRectBound(x0, newStartZ, xW, RES);
            }
            if (shiftZ != 0) {
                int zH = Math.abs(shiftZ);
                int z0 = (shiftZ > 0) ? (oldStartZ + RES) : newStartZ;
                int ox0 = (shiftX > 0) ? newStartX : (newStartX - shiftX);
                int oW = RES - Math.abs(shiftX);
                if (oW > 0) {
                    scanWorldRect(world, ox0, z0, oW, zH, snapX, snapY, snapZ, loadedLimit, seaLevel, bottomY, needBlockLight, scanWater, unloadedFlag);
                    uploadWrappedRectBound(ox0, z0, oW, zH);
                }
            }
            if (scanWater) {
                boolean caveYChanged = (oldCaveSnapY == Integer.MIN_VALUE || Math.abs(snapY - oldCaveSnapY) >= 8);
                int effCaveY = caveYChanged ? snapY : oldCaveSnapY;
                if (caveYChanged) lastCaveSnapY = snapY;
                refreshCaveWaterNearBound(world, snapX, effCaveY, snapZ, caveYChanged ? Integer.MIN_VALUE : oldSnapX, effCaveY, oldSnapZ, seaLevel, bottomY, needBlockLight);
            }
            if (unloadedFlag[0]) hadUnloaded = true;
            markRevised();
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex9);
            GL13.glActiveTexture(prevActive);
        }
    }

    public int getHeightmapTex()  { return heightmapTex; }
    public int getWaterMapTex()   { return waterMapTex; }
    public float getCenterX()     { return Float.isNaN(centerX) ? 0.0f : centerX; }
    public float getCenterZ()     { return Float.isNaN(centerZ) ? 0.0f : centerZ; }
    public float getSpan()        { return SPAN; }
    public int getOriginTexX()    { return originTexX; }
    public int getOriginTexZ()    { return originTexZ; }
    public float getOriginUvX()   { return originTexX / SPAN; }
    public float getOriginUvZ()   { return originTexZ / SPAN; }
    private void markRevised() {
        float mOcc = -500.0f;
        float mMb = -500.0f;
        for (int i = 0, c = 0; i < hmGrid.length; i += 4, c++) {
            float s = hmGrid[i];
            float o = hmGrid[i + 2];
            if (s > mOcc) mOcc = s;
            if (o > mOcc) mOcc = o;
            float mb = mbGrid[c];
            if (mb > mMb) mMb = mb;
        }
        maxOccY = (mOcc > -500.0f) ? mOcc : 322.0f;
        maxMbY = (mMb > -500.0f) ? mMb : 322.0f;
        revision++;
    }

    public int getRevision()      { return revision; }
    public float getMaxOccY()     { return maxOccY; }
    public float getMaxMbY()      { return maxMbY; }

    public boolean coversWorld(ClientWorld world, float camX, float camZ) {
        if (world == null || world != lastWorld || Float.isNaN(centerX) || hadUnloaded) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        int viewDist = (mc != null && mc.options != null) ? mc.options.getViewDistance().getValue() : 10;
        if (viewDist > 8) return false;
        return Math.abs(camX - centerX) < 16.0f && Math.abs(camZ - centerZ) < 16.0f;
    }

    public float sampleCamOutdoor(float camX, float camY, float camZ) {
        if (lastWorld == null || Float.isNaN(centerX)) return 1.0f;
        int cx = (int) Math.floor(camX);
        int cz = (int) Math.floor(camZ);
        float sum = 0.0f;
        float wSum = 0.0f;
        for (int i = 0; i < CAM_OUTDOOR_OFFS.length; i += 3) {
            int wx = cx + CAM_OUTDOOR_OFFS[i];
            int wz = cz + CAM_OUTDOOR_OFFS[i + 1];
            if (Math.abs(wx - centerX) >= HALF - 2 || Math.abs(wz - centerZ) >= HALF - 2) continue;
            int tx = Math.floorMod(wx, RES);
            int tz = Math.floorMod(wz, RES);
            float h = hmGrid[(tz * RES + tx) * 4];
            if (h <= -1500.0f) continue;
            float t = Math.max(0.0f, Math.min(1.0f, (camY - (h - 1.5f)) / 1.4f));
            float s = t * t * (3.0f - 2.0f * t);
            float w = CAM_OUTDOOR_OFFS[i + 2];
            sum += s * w;
            wSum += w;
        }
        return (wSum > 0.0f) ? (sum / wSum) : 1.0f;
    }

    public void destroy() {
        if (heightmapTex != 0) { GL11.glDeleteTextures(heightmapTex); heightmapTex = 0; }
        if (waterMapTex != 0)  { GL11.glDeleteTextures(waterMapTex);  waterMapTex = 0; }
        if (uploadHmBuf != null) { MemoryUtil.memFree(uploadHmBuf); uploadHmBuf = null; }
        if (uploadWmBuf != null) { MemoryUtil.memFree(uploadWmBuf); uploadWmBuf = null; }
    }
}