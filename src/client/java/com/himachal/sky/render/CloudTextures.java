package com.himachal.sky.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

public class CloudTextures {
    public static final int WEATHER_SIZE = 256;
    public static final int BASE_3D_SIZE = 128;
    public static final int DETAIL_3D_SIZE = 64;

    private int weatherTexId;
    private int base3DTexId;
    private int detail3DTexId;
    private boolean initialized;

    public void ensureInit() {
        if (initialized) {
            return;
        }
        weatherTexId = upload2DRGBA(WEATHER_SIZE, CloudNoiseBaker.generateCloudNoiseRGBA(WEATHER_SIZE));
        base3DTexId = upload3DR8(BASE_3D_SIZE, CloudNoiseBaker.generateCloudBase3DR8(BASE_3D_SIZE));
        detail3DTexId = upload3DR8(DETAIL_3D_SIZE, CloudNoiseBaker.generateCloudDetail3DR8(DETAIL_3D_SIZE));
        initialized = true;
    }

    public void bind(int weatherUnit, int baseUnit, int detailUnit) {
        if (!initialized) {
            return;
        }
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + weatherUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, weatherTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0 + baseUnit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, base3DTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0 + detailUnit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, detail3DTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (!initialized) {
            return;
        }
        if (weatherTexId != 0) {
            GL11.glDeleteTextures(weatherTexId);
            weatherTexId = 0;
        }
        if (base3DTexId != 0) {
            GL11.glDeleteTextures(base3DTexId);
            base3DTexId = 0;
        }
        if (detail3DTexId != 0) {
            GL11.glDeleteTextures(detail3DTexId);
            detail3DTexId = 0;
        }
        initialized = false;
    }

    private static int upload2DRGBA(int size, byte[] data) {
        int texId = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
        configureTextureParams(GL11.GL_TEXTURE_2D, false);

        ByteBuffer buf = MemoryUtil.memAlloc(data.length);
        try {
            buf.put(data).flip();
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL11.GL_RGBA8,
                size,
                size,
                0,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                buf
            );
        } finally {
            MemoryUtil.memFree(buf);
        }

        GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        return texId;
    }

    private static int upload3DR8(int size, byte[] data) {
        int texId = GL11.glGenTextures();
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texId);
        configureTextureParams(GL12.GL_TEXTURE_3D, true);

        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        ByteBuffer buf = MemoryUtil.memAlloc(data.length);
        try {
            buf.put(data).flip();
            GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D,
                0,
                GL30.GL_R8,
                size,
                size,
                size,
                0,
                GL11.GL_RED,
                GL11.GL_UNSIGNED_BYTE,
                buf
            );
        } finally {
            MemoryUtil.memFree(buf);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        }

        GL30.glGenerateMipmap(GL12.GL_TEXTURE_3D);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        return texId;
    }

    private static void configureTextureParams(int target, boolean is3D) {
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        if (is3D) {
            GL11.glTexParameteri(target, GL12.GL_TEXTURE_WRAP_R, GL11.GL_REPEAT);
        }
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        GL11.glTexParameteri(target, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
    }
}
