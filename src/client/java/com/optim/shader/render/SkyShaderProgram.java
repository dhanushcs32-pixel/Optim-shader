package com.optim.shader.render;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class SkyShaderProgram {
    private final int programId;
    private final int emptyVao;
    private int prevVao = 0;
    private final Map<String, Integer> uniformCache = new HashMap<>(64);

    public SkyShaderProgram(String vertResourcePath, String fragResourcePath) {
        int vert = compile(GL20.GL_VERTEX_SHADER, loadResource(vertResourcePath));
        int frag = compile(GL20.GL_FRAGMENT_SHADER, loadResource(fragResourcePath));

        programId = GL20.glCreateProgram();
        GL20.glAttachShader(programId, vert);
        GL20.glAttachShader(programId, frag);
        GL20.glLinkProgram(programId);

        if (GL20.glGetProgrami(programId, GL20.GL_LINK_STATUS) == 0) {
            String log = GL20.glGetProgramInfoLog(programId);
            throw new RuntimeException("SkyShaderProgram link failed:\n" + log);
        }

        GL20.glDeleteShader(vert);
        GL20.glDeleteShader(frag);
        emptyVao = GL30.glGenVertexArrays();
    }

    private static int compile(int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(id);
            throw new RuntimeException("Shader compile failed (" + type + "):\n" + log);
        }
        return id;
    }

    private static String loadResource(String path) {
        try (InputStream in = SkyShaderProgram.class.getResourceAsStream(path)) {
            if (in == null) throw new RuntimeException("Missing shader resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read shader resource: " + path, e);
        }
    }

    private int getLocation(String name) {
        return uniformCache.computeIfAbsent(name, n -> GL20.glGetUniformLocation(programId, n));
    }

    public void bind() {
        prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        GL20.glUseProgram(programId);
        GL30.glBindVertexArray(emptyVao);
    }

    public void unbind() {
        GL30.glBindVertexArray(prevVao);
        prevVao = 0;
        GL20.glUseProgram(0);
    }

    public void setUniform1i(String name, int value) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform1i(loc, value);
    }

    public void setUniform1f(String name, float v) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform1f(loc, v);
    }

        public void setUniform2f(String name, float x, float y) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform2f(loc, x, y);
    }
public void setUniform3f(String name, float x, float y, float z) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform3f(loc, x, y, z);
    }

        public void setUniform4fv(String name, float[] values) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform4fv(loc, values);
    }
public void setUniformMatrix4f(String name, Matrix4f mat) {
        int loc = getLocation(name);
        if (loc < 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer fb = stack.mallocFloat(16);
            mat.get(fb);
            GL20.glUniformMatrix4fv(loc, false, fb);
        }
    }
}
