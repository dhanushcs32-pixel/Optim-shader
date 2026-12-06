package com.himachal.sky.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Loads a baked 128^3 fluid-simulated VDB cloud volume (.bin) into a GL_TEXTURE_3D.
 * Supports 1-channel R8 (2 MB) or 4-channel RGBA8 variant packs (8 MB).
 */
public class HeroCloudVolume {
    public static final int DIM = 128;

    private final String resourcePath;
    private final int channels;
    private final boolean repeatXZ;
    private int textureId = 0;

    public HeroCloudVolume(String resourcePath) {
        this(resourcePath, 1, false);
    }

    public HeroCloudVolume(String resourcePath, int channels) {
        this(resourcePath, channels, false);
    }

    public HeroCloudVolume(String resourcePath, int channels, boolean repeatXZ) {
        this.resourcePath = resourcePath;
        this.channels = (channels == 4) ? 4 : 1;
        this.repeatXZ = repeatXZ;
    }

    public void ensureInit() {
        if (textureId != 0) return;

        byte[] raw;
        try (InputStream in = HeroCloudVolume.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new RuntimeException(
                    "Missing baked cloud volume: " + resourcePath +
                    " (copy the .bin into src/main/resources" + resourcePath + ")"
                );
            }
            raw = in.readAllBytes();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read cloud volume: " + resourcePath, e);
        }

        int expectedBytes = DIM * DIM * DIM * channels;
        if (raw.length != expectedBytes) {
            throw new RuntimeException(
                "Invalid volume size for " + resourcePath + ": got " + raw.length + " bytes, expected " + expectedBytes
            );
        }

        int internalFormat = (channels == 4) ? GL11.GL_RGBA8 : GL30.GL_R8;
        int pixelFormat = (channels == 4) ? GL11.GL_RGBA : GL11.GL_RED;

        ByteBuffer buf = MemoryUtil.memAlloc(expectedBytes);
        try {
            buf.put(raw).flip();

            textureId = GL11.glGenTextures();
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, textureId);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D, 0, internalFormat,
                DIM, DIM, DIM, 0,
                pixelFormat, GL11.GL_UNSIGNED_BYTE, buf
            );
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

            int wrapXZ = repeatXZ ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE;
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, wrapXZ);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, wrapXZ);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    public void bind(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, textureId);
    }

    public void destroy() {
        if (textureId != 0) { GL11.glDeleteTextures(textureId); textureId = 0; }
    }
}
