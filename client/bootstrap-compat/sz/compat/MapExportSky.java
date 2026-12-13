package sz.compat;

import static org.lwjgl.opengl.GL45.*;

/** Re-render just the currently bound sky layers into the six OpenGL cubemap faces. */
public final class MapExportSky {
    private static final int SIZE = 1024;
    private static final int[] PACK = {GL_PACK_ROW_LENGTH, GL_PACK_IMAGE_HEIGHT, GL_PACK_SKIP_ROWS,
        GL_PACK_SKIP_PIXELS, GL_PACK_SKIP_IMAGES, GL_PACK_ALIGNMENT};
    // Rows of the view matrix: right, up, backward, in +X -X +Y -Y +Z -Z order.
    private static final int[][] AXES = {{-3,-2,-1},{3,-2,1},{1,3,-2},{1,-3,2},{1,-2,-3},{-1,-2,3}};
    private static final float[] PROJECTION = {1,0,0,0, 0,1,0,0, 0,0,-1.002f,-1, 0,0,-.2002f,0};
    private static MapExportSky requested;
    private final Thread owner = Thread.currentThread();
    private int framebuffer, texture;
    byte[] pixels;
    String problem;

    void arm() { requested = this; }
    void release() {
        if (requested == this) requested = null;
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
        if (texture != 0) glDeleteTextures(texture);
        framebuffer = texture = 0;
    }

    public static void layer(Object mesh) {
        MapExportSky capture = requested;
        if (capture == null || capture.owner != Thread.currentThread()) return;
        try {
            capture.draw(mesh);
        } catch (Exception ex) {
            capture.problem = ex.toString();
            capture.release();
        }
    }

    public static void finish() {
        MapExportSky capture = requested;
        if (capture == null || capture.owner != Thread.currentThread() || capture.texture == 0) return;
        try {
            capture.pixels = read(capture.texture, SIZE);
        } catch (RuntimeException | OutOfMemoryError ex) {
            capture.problem = ex.toString();
        } finally {
            capture.release();
        }
    }

    static byte[] read(int id, int size) {
        return readRgb(id, Math.multiplyExact(18, size * size));
    }

    static byte[] readRgb(int id, int bytes) {
        return readPixels(id, 0, GL_RGB, bytes);
    }

    static byte[] readPixels(int id, int level, int format, int bytes) {
        int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        int[] previous = new int[PACK.length];
        for (int i = 0; i < PACK.length; i++) previous[i] = glGetInteger(PACK[i]);
        byte[] data = new byte[bytes];
        var buffer = org.lwjgl.system.MemoryUtil.memAlloc(data.length);
        try {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            for (int p : PACK) glPixelStorei(p, p == GL_PACK_ALIGNMENT ? 1 : 0);
            glGetTextureImage(id, level, format, GL_UNSIGNED_BYTE, buffer);
            buffer.get(data);
            return data;
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(buffer);
            for (int i = 0; i < PACK.length; i++) glPixelStorei(PACK[i], previous[i]);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        }
    }

    private void draw(Object mesh) throws ReflectiveOperationException {
        int program = glGetInteger(GL_CURRENT_PROGRAM);
        if (program == 0) return;
        int view = glGetUniformLocation(program, "viewMat"), proj = glGetUniformLocation(program, "projMat");
        if (view < 0 || proj < 0) return;
        float[] v = new float[16], p = new float[16];
        glGetUniformfv(program, view, v);
        glGetUniformfv(program, proj, p);
        int previous = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int[] viewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        try {
            if (scissor) glDisable(GL_SCISSOR_TEST);
            if (texture == 0) {
                texture = glCreateTextures(GL_TEXTURE_2D_ARRAY);
                glTextureStorage3D(texture, 1, GL_RGBA8, SIZE, SIZE, 6);
                glClearTexImage(texture, 0, GL_RGBA, GL_UNSIGNED_BYTE, (java.nio.ByteBuffer)null);
                framebuffer = glCreateFramebuffers();
            }
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
            glViewport(0, 0, SIZE, SIZE);
            glUniformMatrix4fv(proj, false, PROJECTION);
            for (int face = 0; face < 6; face++) {
                glNamedFramebufferTextureLayer(framebuffer, GL_COLOR_ATTACHMENT0, texture, 0, face);
                if (glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
                    throw new IllegalStateException("Sky framebuffer incomplete");
                float[] rotation = new float[16];
                rotation[15] = 1;
                for (int row = 0; row < 3; row++) {
                    int axis = AXES[face][row];
                    rotation[4 * (Math.abs(axis) - 1) + row] = Integer.signum(axis);
                }
                glUniformMatrix4fv(view, false, rotation);
                MapExport.call(mesh, "return", "void");
            }
        } finally {
            glUniformMatrix4fv(view, false, v);
            glUniformMatrix4fv(proj, false, p);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previous);
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            if (scissor) glEnable(GL_SCISSOR_TEST);
        }
    }
}
