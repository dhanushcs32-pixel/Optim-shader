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
        "/assets/himachalsky/volumes/cumulus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume congestusHero = new HeroCloudVolume(
        "/assets/himachalsky/volumes/congestus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume cumulonimbusHero = new HeroCloudVolume(
        "/assets/himachalsky/volumes/cumulonimbus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume stratocumulusHero = new HeroCloudVolume(
        "/assets/himachalsky/volumes/stratocumulus_pack_128_rgba.bin",
        4
    );
    private final HeroCloudVolume overcastHero = new HeroCloudVolume(
        "/assets/himachalsky/volumes/overcast_pack_128_rgba.bin",
        4,
        true // XZ-seamless GL_REPEAT for Stratus & Nimbostratus
    );
    private final CloudMap2D midCloudsMap = new CloudMap2D(
        "/assets/himachalsky/textures/clouds/mid_clouds_1024_rgba.png"
    );
    private final CloudMap2D highCloudsMap = new CloudMap2D(
        "/assets/himachalsky/textures/clouds/high_clouds_1024_rgba.png"
    );
    private final Matrix4f invViewProj = new Matrix4f();
    private final Matrix4f viewNoTrans = new Matrix4f();
    private final CloudUniforms uniforms = new CloudUniforms();
    private final CloudWeatherSystem weatherSystem = new CloudWeatherSystem();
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
            congestusHero.ensureInit();
            cumulonimbusHero.ensureInit();
            stratocumulusHero.ensureInit();
            overcastHero.ensureInit();
            midCloudsMap.ensureInit();
            highCloudsMap.ensureInit();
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
        int activeLowBind = (spectrum.cloudGenus == 12) ? weatherSystem.lowGenus : spectrum.cloudGenus;
        switch (activeLowBind) {
            case 1 -> congestusHero.bind(3);
            case 2 -> cumulonimbusHero.bind(3);
            case 4 -> stratocumulusHero.bind(3);
            case 5, 6 -> overcastHero.bind(3);
            default -> cumulusHero.bind(3);
        }
        midCloudsMap.bind(4);
        highCloudsMap.bind(5);

        shader.setUniform1i("uCloudWeatherMap", 0);
        shader.setUniform1i("uCloudBase3D", 1);
        shader.setUniform1i("uCloudDetail3D", 2);
        shader.setUniform1i("uCumulusHero3D", 3);
        shader.setUniform1i("uMidClouds2D", 4);
        shader.setUniform1i("uHighClouds2D", 5);

        shader.setUniformMatrix4f("uInvViewProj", invViewProj);
        float elapsedSec = (System.nanoTime() - startTimeNanos) * 1e-9f;
        spectrum.apply(uniforms, ctx.world());
        weatherSystem.update(ctx.world(), ctx.tickCounter().getTickDelta(false), spectrum);
        uniforms.lowGenus    = weatherSystem.lowGenus;
        uniforms.lowAlt      = weatherSystem.lowAlt;
        uniforms.lowCov      = weatherSystem.lowCov;
        uniforms.midGenus    = weatherSystem.midGenus;
        uniforms.midAlt      = weatherSystem.midAlt;
        uniforms.midOp       = weatherSystem.midOp;
        uniforms.highGenus   = weatherSystem.highGenus;
        uniforms.highAlt     = weatherSystem.highAlt;
        uniforms.highOp      = weatherSystem.highOp;
        uniforms.stormDarken = weatherSystem.stormDarken;

        // Keep Minecraft's vanilla terrain fog matched to our sky dome horizon (fixes orange night horizon)
        float sd = weatherSystem.stormDarken;
        float nf = uniforms.nightFactor;
        float stormR = 0.28f * (1.0f - nf * 0.88f);
        float stormG = 0.32f * (1.0f - nf * 0.88f);
        float stormB = 0.38f * (1.0f - nf * 0.85f);
        spectrum.activeFogColor.set(
            uniforms.skyHorizon.x * (1.0f - sd * 0.72f) + stormR * (sd * 0.72f),
            uniforms.skyHorizon.y * (1.0f - sd * 0.72f) + stormG * (sd * 0.72f),
            uniforms.skyHorizon.z * (1.0f - sd * 0.72f) + stormB * (sd * 0.72f)
        );
        spectrum.fogColorReady = true;
        uniforms.syncPrecompute(elapsedSec);
        Vec3d cam = ctx.camera().getPos();
        uniforms.upload(shader, (float) cam.x, (float) cam.y, (float) cam.z);

        // Full-res sky draw at z = 1.0 (hardware early-Z skips all terrain pixels)
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        shader.unbind();

        // Cleanly unbind 2D/3D textures and force-sync GlStateManager unit 0 + VAO + program
        GL13.glActiveTexture(GL13.GL_TEXTURE5);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL13.glActiveTexture(GL13.GL_TEXTURE4);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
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
