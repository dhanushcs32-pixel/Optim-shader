package com.optim.shader.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

/**
 * Reusable per-event frame state snapshot:
 * Inverts camera matrices once and saves/restores OpenGL FBO, viewport, VAO, and
 * Minecraft texture units 0..2 once per Fabric render hook instead of per pass.
 */
public final class FrameContext {
    public ClientWorld world;
    public Camera camera;
    public boolean isOverworld;
    public boolean isNether;
    public boolean isEnd;

    public final Matrix4f projMat = new Matrix4f();
    public final Matrix4f viewMat = new Matrix4f();
    public final Matrix4f invProj = new Matrix4f();
    public final Matrix4f invView = new Matrix4f();
    public final Matrix4f viewNoTrans = new Matrix4f();
    public final Matrix4f viewProjNoTrans = new Matrix4f();
    public final Matrix4f invViewProj = new Matrix4f();

    public float depthLinA;
    public float depthLinB;
    public float camX, camY, camZ;
    public float elapsedSec;

    public int prevDrawFbo;
    public int prevReadFbo;
    public int prevVao;
    public int prevProgram;
    public boolean prevScissorEnabled;
    public final int[] prevScissorBox = new int[4];
    public final int[] prevColorMask = new int[4];
    public final int[] viewport = new int[4];
    public final int[] savedMcTex2D = new int[3];
    private boolean hasCachedMats = false;

    public void begin(WorldRenderContext ctx, float elapsedSec) {
        begin(ctx, elapsedSec, true, true);
    }

    public void begin(WorldRenderContext ctx, float elapsedSec, boolean needViewProjNoTrans, boolean needInvViewProj) {
        this.world = ctx.world();
        this.camera = ctx.camera();
        this.elapsedSec = elapsedSec;

        this.isNether = (world != null && world.getRegistryKey() == World.NETHER);
        this.isEnd = (world != null && world.getRegistryKey() == World.END);
        this.isOverworld = !isNether && !isEnd;

        if (camera != null) {
            Vec3d p = camera.getPos();
            this.camX = (float) p.x;
            this.camY = (float) p.y;
            this.camZ = (float) p.z;
        } else {
            this.camX = 0f; this.camY = 64f; this.camZ = 0f;
        }

        Matrix4f newProj = ctx.projectionMatrix();
        Matrix4f newView = ctx.positionMatrix();
        if (!hasCachedMats || !projMat.equals(newProj)) {
            projMat.set(newProj);
            invProj.set(projMat).invert();
            depthLinA = 2.0f * invProj.m23();
            depthLinB = invProj.m33() - invProj.m23();
        }
        if (!hasCachedMats || !viewMat.equals(newView)) {
            viewMat.set(newView);
            invView.set(viewMat).invert();
        }
        hasCachedMats = true;

        if (needViewProjNoTrans) {
            viewNoTrans.set(viewMat);
            viewNoTrans.m30(0f).m31(0f).m32(0f);
            viewProjNoTrans.set(projMat).mul(viewNoTrans);
            if (needInvViewProj) {
                invViewProj.set(viewProjNoTrans).invert();
            }
        }

        prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        prevVao     = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        prevProgram = GL11.glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM);
        prevScissorEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissorBox);
        if (prevScissorEnabled) GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, prevColorMask);
        GL11.glColorMask(true, true, true, true);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        for (int u = 0; u < 3; u++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            savedMcTex2D[u] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        }
    }

    public void restoreFboAndViewport() {
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
        GL11.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
    }

    public void end() {
        restoreFboAndViewport();
        for (int u = 2; u >= 0; u--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + u);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, savedMcTex2D[u]);
        }
        GL30.glBindVertexArray(prevVao);
        GL11.glScissor(prevScissorBox[0], prevScissorBox[1], prevScissorBox[2], prevScissorBox[3]);
        if (prevScissorEnabled) {
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
        } else {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
        GL11.glColorMask(prevColorMask[0] != 0, prevColorMask[1] != 0, prevColorMask[2] != 0, prevColorMask[3] != 0);
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.enableCull();
        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
        BufferRenderer.resetCurrentVertexBuffer();
        GlStateManager._glUseProgram(prevProgram);
    }
}