package com.himachal.sky.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * Loads a seamless 1024x1024 RGBA8 PNG cloud map into a mipmapped GL_REPEAT 2D texture.
 */
public class CloudMap2D {
    private final String resourcePath;
    private int textureId = 0;

    public CloudMap2D(String resourcePath) {
        this.resourcePath = resourcePath;
    }

    public void ensureInit() {
        if (textureId != 0) return;

        byte[] raw;
        try (InputStream in = CloudMap2D.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new RuntimeException(
                    "Missing 2D cloud map: " + resourcePath +
                    " (copy the PNG into src/main/resources" + resourcePath + ")"
                );
            }
            raw = in.readAllBytes();
        } catch (IOException e) {
            throw new RuntimeException("Failed to read 2D cloud map: " + resourcePath, e);
        }

        ByteBuffer fileBuf = MemoryUtil.memAlloc(raw.length);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            fileBuf.put(raw).flip();
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            IntBuffer comp = stack.mallocInt(1);

            STBImage.stbi_set_flip_vertically_on_load(false);
            ByteBuffer pixels = STBImage.stbi_load_from_memory(fileBuf, w, h, comp, 4);
            if (pixels == null) {
                throw new RuntimeException("STBImage failed to decode " + resourcePath + ": " + STBImage.stbi_failure_reason());
            }

            try {
                textureId = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glTexImage2D(
                    GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8,
                    w.get(0), h.get(0), 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels
                );
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);

                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            } finally {
                STBImage.stbi_image_free(pixels);
            }
        } finally {
            MemoryUtil.memFree(fileBuf);
        }
    }

    public void bind(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
    }
}
