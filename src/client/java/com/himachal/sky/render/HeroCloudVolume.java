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
 * Loads a baked 128^3 R8 fluid-simulated VDB cloud volume (.bin) into a GL_TEXTURE_3D.
 */
public class HeroCloudVolume {
    public static final int DIM = 128;
    public static final int EXPECTED_BYTES = DIM * DIM * DIM;

    private final String resourcePath;
    private int textureId = 0;

    public HeroCloudVolume(String resourcePath) {
        this.resourcePath = resourcePath;
    }

    public void ensureInit() {
        if (textureId != 0) return;

        byte[] raw;
        try (InputStream in = HeroCloudVolume.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new RuntimeException(
                    "Missing baked cloud volume: " + resourcePath +
                    " (copy cumulus_hero_128.bin into src/main/resources" + resourcePath + ")"
                );
            }
            raw = in.readAllBytes();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read cloud volume: " + resourcePath, e);
        }

        if (raw.length != EXPECTED_BYTES) {
            throw new RuntimeException(
                "Invalid volume size for " + resourcePath + ": got " + raw.length + " bytes, expected " + EXPECTED_BYTES
            );
        }

        ByteBuffer buf = MemoryUtil.memAlloc(EXPECTED_BYTES);
        try {
            buf.put(raw).flip();

            textureId = GL11.glGenTextures();
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, textureId);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL12.glTexImage3D(
                GL12.GL_TEXTURE_3D, 0, GL30.GL_R8,
                DIM, DIM, DIM, 0,
                GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf
            );
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

            // Linear filtering + CLAMP_TO_EDGE preserves the 3-voxel zero border cleanly
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_R, GL12.GL_CLAMP_TO_EDGE);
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
