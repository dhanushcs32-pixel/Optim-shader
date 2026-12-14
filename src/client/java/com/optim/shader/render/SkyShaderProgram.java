package com.optim.shader.render;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;


import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class SkyShaderProgram {
    private static final String SHADER_ROOT = "/assets/optimshader/shaders/";

    private int programId;
    private final Map<String, Integer> uniformCache = new HashMap<>(64);

    public SkyShaderProgram(String vertResourcePath, String fragResourcePath) {
        int vert = compile(GL20.GL_VERTEX_SHADER, loadResource(vertResourcePath), vertResourcePath);
        int frag = compile(GL20.GL_FRAGMENT_SHADER, loadResource(fragResourcePath), fragResourcePath);

        programId = GL20.glCreateProgram();
        GL20.glAttachShader(programId, vert);
        GL20.glAttachShader(programId, frag);
        GL20.glLinkProgram(programId);

        if (GL20.glGetProgrami(programId, GL20.GL_LINK_STATUS) == 0) {
            String log = GL20.glGetProgramInfoLog(programId);
            throw new RuntimeException("SkyShaderProgram link failed (" + vertResourcePath + " + " + fragResourcePath + "):\n" + log);
        }

        GL20.glDeleteShader(vert);
        GL20.glDeleteShader(frag);
    }

    private static int compile(int type, String src, String label) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == 0) {
            String log = GL20.glGetShaderInfoLog(id);
            throw new RuntimeException("Shader compile failed (" + label + "):\n" + log);
        }
        return id;
    }

    private static String loadResource(String path) {
        return loadResourceRecursive(path, new HashSet<>());
    }

    private static String loadResourceRecursive(String path, Set<String> included) {
        String raw;
        try (InputStream in = SkyShaderProgram.class.getResourceAsStream(path)) {
            if (in == null) throw new RuntimeException("Missing shader resource: " + path);
            raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to read shader resource: " + path, e);
        }
        if (!raw.contains("#include")) return raw;

        StringBuilder out = new StringBuilder(raw.length() + 1024);
        String[] lines = raw.split("\\r?\\n");
        for (String line : lines) {
            String t = line.trim();
            String inc = null;
            if (t.startsWith("#include \"") && t.endsWith("\"")) {
                inc = t.substring(10, t.length() - 1);
            } else if (t.startsWith("// #include \"") && t.endsWith("\"")) {
                inc = t.substring(13, t.length() - 1);
            } else if (t.startsWith("//#include \"") && t.endsWith("\"")) {
                inc = t.substring(12, t.length() - 1);
            }
            if (inc != null) {
                String fullInc = inc.startsWith("/") ? inc : (SHADER_ROOT + inc);
                if (included.add(fullInc)) {
                    out.append(loadResourceRecursive(fullInc, included)).append('\n');
                }
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private int getLocation(String name) {
        return uniformCache.computeIfAbsent(name, n -> {
            int loc = GL20.glGetUniformLocation(programId, n);
            if (loc < 0 && !n.endsWith("[0]")) {
                loc = GL20.glGetUniformLocation(programId, n + "[0]");
            }
            return loc;
        });
    }

    public void bind() {
        GL20.glUseProgram(programId);
        GL30.glBindVertexArray(GlUtils.getEmptyVao());
    }

    public void unbind() {
        GL20.glUseProgram(0);
    }

    public void destroy() {
        if (programId != 0) {
            GL20.glDeleteProgram(programId);
            programId = 0;
        }
        uniformCache.clear();
    }

    public void setUniform1i(String name, int value) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform1i(loc, value);
    }

    public void setUniform2i(String name, int x, int y) {
        int loc = getLocation(name);
        if (loc >= 0) GL20.glUniform2i(loc, x, y);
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
        FloatBuffer fb = GlUtils.getMat4UploadBuf();
        mat.get(fb);
        GL20.glUniformMatrix4fv(loc, false, fb);
    }
}