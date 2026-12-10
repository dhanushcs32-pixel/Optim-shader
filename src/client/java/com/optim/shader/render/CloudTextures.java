package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

public class CloudTextures {
    public static final int WEATHER_SIZE = 256;
    public static final int DETAIL_3D_SIZE = 64;

    private int weatherTexId;
    private int detail3DTexId;
    private int waterDerivTexId;
    private boolean initialized;
    private volatile byte[] preWeather;
    private volatile byte[] preDetail3D;
    private volatile float[] preWaterDeriv;

    public void preloadCpu() {
        if (initialized) return;
        if (preWeather == null)    preWeather    = CloudNoiseBaker.generateCloudNoiseRGBA(WEATHER_SIZE);
        if (preWaterDeriv == null) preWaterDeriv = CloudNoiseBaker.generateWaterDerivRGBA(WEATHER_SIZE, preWeather);
        if (preDetail3D == null)   preDetail3D   = CloudNoiseBaker.generateCloudDetail3DR8(DETAIL_3D_SIZE);
    }

    public void ensureInit() {
        if (initialized) return;
        byte[] wData  = (preWeather != null) ? preWeather : CloudNoiseBaker.generateCloudNoiseRGBA(WEATHER_SIZE);
        float[] wdData = (preWaterDeriv != null) ? preWaterDeriv : CloudNoiseBaker.generateWaterDerivRGBA(WEATHER_SIZE, wData);
        byte[] dData  = (preDetail3D != null) ? preDetail3D : CloudNoiseBaker.generateCloudDetail3DR8(DETAIL_3D_SIZE);
        preWeather = null;
        preWaterDeriv = null;
        preDetail3D = null;
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        try {
            weatherTexId = upload2DRGBA(WEATHER_SIZE, wData);
            waterDerivTexId = upload2DRGBA16F(WEATHER_SIZE, wdData);
            detail3DTexId = upload3DR8(DETAIL_3D_SIZE, dData);
            initialized = true;
        } finally {
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        }
    }

    public void bindWeather(int weatherUnit) {
        if (!initialized) return;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + weatherUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, weatherTexId);
    }

    public void bindWaterDeriv(int unit) {
        if (!initialized) return;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, waterDerivTexId);
    }

    public void bind(int weatherUnit, int detailUnit) {
        if (!initialized) return;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + weatherUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, weatherTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0 + detailUnit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, detail3DTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (!initialized) return;
        if (weatherTexId != 0)    { GL11.glDeleteTextures(weatherTexId);    weatherTexId = 0; }
        if (waterDerivTexId != 0) { GL11.glDeleteTextures(waterDerivTexId); waterDerivTexId = 0; }
        if (detail3DTexId != 0)   { GL11.glDeleteTextures(detail3DTexId);   detail3DTexId = 0; }
        initialized = false;
    }

    private static int upload2DRGBA(int size, byte[] data) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int texId = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

            ByteBuffer buf = MemoryUtil.memAlloc(data.length);
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                buf.put(data).flip();
                GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                    size, size, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf
                );
            } finally {
                MemoryUtil.memFree(buf);
            }

            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
        }
        return texId;
    }

    private static int upload2DRGBA16F(int size, float[] data) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int texId = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

            FloatBuffer buf = MemoryUtil.memAllocFloat(data.length);
            try (GlUnpackGuard ignored = new GlUnpackGuard(4)) {
                buf.put(data).flip();
                GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F,
                    size, size, 0,
                    GL11.GL_RGBA, GL11.GL_FLOAT, buf
                );
            } finally {
                MemoryUtil.memFree(buf);
            }

            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
        }
        return texId;
    }

    private static int upload3DR8(int size, byte[] data) {
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex = GL11.glGetInteger(GL12.GL_TEXTURE_BINDING_3D);
        int texId = GL11.glGenTextures();
        try {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, texId);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

        ByteBuffer buf = MemoryUtil.memAlloc(data.length);
        try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
            buf.put(data).flip();
            GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D, 0, GL30.GL_R8,
                size, size, size, 0,
                GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf
            );
        } finally {
            MemoryUtil.memFree(buf);
        }
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, prevTex);
            GL13.glActiveTexture(prevActive);
        }
        return texId;
    }
}