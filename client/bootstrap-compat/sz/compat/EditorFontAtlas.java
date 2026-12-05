package sz.compat;

import imgui.ImGui;
import java.lang.reflect.InvocationTargetException;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

public final class EditorFontAtlas {
    private static final int UNPACK_BUFFER = 0x88ec;
    private static final int UNPACK_BINDING = 0x88ef;
    private static final int[] UNPACK_STATE = {0x0cf2, 0x0cf3, 0x0cf4, 0x0cf5};

    private EditorFontAtlas() {}

    public static void ensure(Object renderer) {
        var atlas = ImGui.getIO().getFonts();
        int previousAtlasTexture = atlas.getTexID();
        if (atlas.isBuilt() && previousAtlasTexture != 0) return;
        int previousTexture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int previousBuffer = GL11.glGetInteger(UNPACK_BINDING);
        int[] previous = new int[UNPACK_STATE.length];
        for (int i = 0; i < previous.length; i++) previous[i] = GL11.glGetInteger(UNPACK_STATE[i]);
        try {
            GL15.glBindBuffer(UNPACK_BUFFER, 0);
            for (int name : UNPACK_STATE) GL11.glPixelStorei(name, name == GL11.GL_UNPACK_ALIGNMENT ? 1 : 0);
            renderer.getClass().getMethod("this").invoke(renderer);
        } catch (InvocationTargetException failure) {
            throw new IllegalStateException("Could not build the editor font atlas", failure.getCause());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Editor font renderer ABI changed", failure);
        } finally {
            for (int i = 0; i < previous.length; i++) GL11.glPixelStorei(UNPACK_STATE[i], previous[i]);
            GL15.glBindBuffer(UNPACK_BUFFER, previousBuffer);
            int texture = previousAtlasTexture != 0 && previousTexture == previousAtlasTexture ? atlas.getTexID() : previousTexture;
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        }
        if (!atlas.isBuilt() || atlas.getTexID() == 0) {
            throw new IllegalStateException("Editor font renderer did not upload the atlas");
        }
    }
}
