package com.himachal.sky.render;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;

public class SkyRenderer {
    private final SkySpectrumController spectrum;
    private SkyShaderProgram shader;
    private final CloudTextures cloudTextures = new CloudTextures();
    private final HeroCloudVolume cumulusHero = new HeroCloudVolume(
        "/assets/himachalsky/volumes/cumulus_hero_128.bin"
    );
    private final Matrix4f invViewProj = new Matrix4f();
    private final Matrix4f viewNoTrans = new Matrix4f();
    private final CloudUniforms uniforms = new CloudUniforms();
    private final long startTimeNanos = System.nanoTime();

    public SkyRenderer(SkySpectrumController spectrum) {
        this.spectrum = spectrum;
    }

    private void ensureInit() {
        if (shader == null) {
            shader = new SkyShaderProgram(
                "/assets/himachalsky/shaders/sky_dome.vsh",
                "/assets/himachalsky/shaders/sky_dome.fsh"
            );
            cloudTextures.ensureInit();
            cumulusHero.ensureInit();
        }
    }

    public void render(WorldRenderContext ctx) {
        ensureInit();

        // Strip translation so vRayDir is a pure world-space direction vector
        viewNoTrans.set(ctx.positionMatrix());
        viewNoTrans.m30(0f).m31(0f).m32(0f);
        invViewProj.set(ctx.projectionMatrix()).mul(viewNoTrans).invert();

        // Use RenderSystem so GlStateManager's shadow cache stays 100% synced (fixes GUI culling)
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();

        shader.bind();
        cloudTextures.bind(0, 1, 2);
        cumulusHero.bind(3);
        shader.setUniform1i("uCloudWeatherMap", 0);
        shader.setUniform1i("uCloudBase3D", 1);
        shader.setUniform1i("uCloudDetail3D", 2);
        shader.setUniform1i("uCumulusHero3D", 3);

        shader.setUniformMatrix4f("uInvViewProj", invViewProj);
        float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
        spectrum.apply(uniforms, ctx.world());
        uniforms.syncPrecompute(elapsedSec);
        Vec3d cam = ctx.camera().getPos();
        uniforms.upload(shader, (float) cam.x, (float) cam.y, (float) cam.z);

        // Full-res sky draw at z = 1.0 (hardware early-Z skips all terrain pixels)
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        shader.unbind();

        // Cleanly unbind 3D textures and force-sync GlStateManager unit 0 + VAO + program
        GL13.glActiveTexture(GL13.GL_TEXTURE3);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE2);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        RenderSystem.activeTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        RenderSystem.bindTexture(0);

        RenderSystem.depthMask(true);
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.enableCull();
        BufferRenderer.resetCurrentVertexBuffer();
        GlStateManager._glUseProgram(0);
    }
}
