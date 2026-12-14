package com.optim.shader.render;

import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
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
 * Decodes 1024x1024 RGBA8 PNG cloud maps off-thread via STBImage and uploads to mipmapped GL_REPEAT 2D texture.
 */
public class CloudMap2D {
    private final String resourcePath;
    private int textureId = 0;
    private volatile ByteBuffer prePixels = null;
    private volatile int preW = 0;
    private volatile int preH = 0;

    public CloudMap2D(String resourcePath) {
        this.resourcePath = resourcePath;
    }

    private ByteBuffer decodePixels(int[] outWH) throws IOException {
        byte[] raw;
        try (InputStream in = CloudMap2D.class.getResourceAsStream(resourcePath)) {
            if (in == null) throw new RuntimeException("Missing 2D cloud map: " + resourcePath);
            raw = in.readAllBytes();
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
            outWH[0] = w.get(0);
            outWH[1] = h.get(0);
            return pixels;
        } finally {
            MemoryUtil.memFree(fileBuf);
        }
    }

    public void preloadCpu() {
        if (textureId != 0 || prePixels != null) return;
        try {
            int[] wh = new int[2];
            ByteBuffer px = decodePixels(wh);
            preW = wh[0];
            preH = wh[1];
            prePixels = px;
        } catch (Throwable ignored) {}
    }

    public void ensureInit() {
        if (textureId != 0) return;

        ByteBuffer pixels = prePixels;
        int w = preW;
        int h = preH;
        prePixels = null;
        if (pixels == null) {
            try {
                int[] wh = new int[2];
                pixels = decodePixels(wh);
                w = wh[0];
                h = wh[1];
            } catch (IOException e) {
                throw new RuntimeException("Failed to read 2D cloud map: " + resourcePath, e);
            }
        }

        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE8);
        int prevTex2D = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            textureId = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            try (GlUnpackGuard ignored = new GlUnpackGuard(1)) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
            }
            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);

            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR_MIPMAP_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex2D);
            GL13.glActiveTexture(prevActive);
            RenderSystem.activeTexture(GL13.GL_TEXTURE0);
            STBImage.stbi_image_free(pixels);
        }
    }

    public void bind(int unit) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, textureId);
    }

    public void destroy() {
        if (textureId != 0) { GL11.glDeleteTextures(textureId); textureId = 0; }
        ByteBuffer px = prePixels;
        prePixels = null;
        if (px != null) STBImage.stbi_image_free(px);
    }
}