package com.himachal.sky.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

public class CloudTextures {
    public static final int WEATHER_SIZE = 256;
    public static final int DETAIL_3D_SIZE = 64;

    private int weatherTexId;
    private int detail3DTexId;
    private boolean initialized;

    public void ensureInit() {
        if (initialized) return;
        weatherTexId = upload2DRGBA(WEATHER_SIZE, CloudNoiseBaker.generateCloudNoiseRGBA(WEATHER_SIZE));
        detail3DTexId = upload3DR8(DETAIL_3D_SIZE, CloudNoiseBaker.generateCloudDetail3DR8(DETAIL_3D_SIZE));
        initialized = true;
    }

        public void bindWeather(int weatherUnit) {
        if (!initialized) return;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + weatherUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, weatherTexId);
    }
public void bind(int weatherUnit, int detailUnit) {
        if (!initialized) return;
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + weatherUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, weatherTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0 + detailUnit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, detail3DTexId);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
    }

    public void destroy() {
        if (!initialized) return;
        if (weatherTexId != 0) {
            GL11.glDeleteTextures(weatherTexId);
            weatherTexId = 0;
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
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

        ByteBuffer buf = MemoryUtil.memAlloc(data.length);
        try {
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
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        return texId;
    }

    private static int upload3DR8(int size, byte[] data) {
        int texId = GL11.glGenTextures();
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texId);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL11.GL_REPEAT);
        // Bilinear 3D filtering (8-tap instead of 16-tap trilinear) halves 3D detail bandwidth
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
        ByteBuffer buf = MemoryUtil.memAlloc(data.length);
        try {
            buf.put(data).flip();
            GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D, 0, GL30.GL_R8,
                size, size, size, 0,
                GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf
            );
        } finally {
            MemoryUtil.memFree(buf);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        }

        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        return texId;
    }
}
