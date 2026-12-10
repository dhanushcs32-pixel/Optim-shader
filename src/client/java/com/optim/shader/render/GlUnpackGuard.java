package com.optim.shader.render;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL21;

/**
 * RAII guard that saves all OpenGL pixel-unpack states, resets them for clean
 * tightly-packed texture uploads, and restores the prior driver state on close().
 */
public final class GlUnpackGuard implements AutoCloseable {
    private final int prevUnpackBuffer;
    private final int prevRowLength;
    private final int prevSkipRows;
    private final int prevSkipPixels;
    private final int prevImageHeight;
    private final int prevSkipImages;
    private final int prevAlignment;

    public GlUnpackGuard(int alignment) {
        this.prevUnpackBuffer = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        this.prevRowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
        this.prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        this.prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
        this.prevImageHeight = GL11.glGetInteger(GL12.GL_UNPACK_IMAGE_HEIGHT);
        this.prevSkipImages = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_IMAGES);
        this.prevAlignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);

        if (this.prevUnpackBuffer != 0) {
            GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, alignment);
    }

    @Override
    public void close() {
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlignment);
        GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, prevSkipImages);
        GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, prevImageHeight);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLength);
        if (prevUnpackBuffer != 0) {
            GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpackBuffer);
        }
    }
}
