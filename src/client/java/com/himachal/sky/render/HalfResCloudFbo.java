package com.himachal.sky.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

public class HalfResCloudFbo {
    private int fboId = 0;
    private int colorTexId = 0;
    private int width = 0;
    private int height = 0;

    public void ensureSize(int fullWidth, int fullHeight) {
        int targetW = Math.max(1, fullWidth / 2);
        int targetH = Math.max(1, fullHeight / 2);
        if (fboId != 0 && width == targetW && height == targetH) {
            return;
        }
        destroy();

        width = targetW;
        height = targetH;

        colorTexId = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorTexId);
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F,
            width, height, 0,
            GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null
        );
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);

        fboId = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fboId);
        GL30.glFramebufferTexture2D(
            GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
            GL11.GL_TEXTURE_2D, colorTexId, 0
        );
        if (GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new RuntimeException("HalfResCloudFbo incomplete");
        }
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
    }

    public void bindForWrite() {
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fboId);
        GL11.glViewport(0, 0, width, height);
    }

    public int getColorTextureId() {
        return colorTexId;
    }

    public void destroy() {
        if (colorTexId != 0) { GL11.glDeleteTextures(colorTexId); colorTexId = 0; }
        if (fboId != 0) { GL30.glDeleteFramebuffers(fboId); fboId = 0; }
        width = 0;
        height = 0;
    }
}
