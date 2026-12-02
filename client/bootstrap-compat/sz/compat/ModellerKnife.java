package sz.compat;

import org.lwjgl.glfw.GLFW;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class ModellerKnife {
    private static int cutCount = 1;

    private static boolean shiftDown() {
        long window = GLFW.glfwGetCurrentContext();
        return window != 0 && (GLFW.glfwGetKey(window, GLFW.GLFW_KEY_LEFT_SHIFT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_RIGHT_SHIFT) == GLFW.GLFW_PRESS);
    }

    public static void wheel(int delta) {
        cutCount = shiftDown() ? Math.max(1, Math.min(511, cutCount + Integer.signum(delta))) : 1;
    }

    public static void frame() {
        if (!shiftDown()) cutCount = 1;
    }

    static float[] positions(float cursor, boolean evenlySpaced, int count) {
        if (!evenlySpaced) return new float[]{cursor};
        int cuts = Math.max(1, Math.min(511, count));
        float[] result = new float[cuts];
        for (int i = 0; i < cuts; i++) result[i] = (i + 1f) / (cuts + 1f);
        return result;
    }

    public static void preview(Object tool, Object state, Collection<?> edges, float cursor) throws ReflectiveOperationException {
        var draw = tool.getClass().getMethod("break", state.getClass(), Collection.class, float.class);
        for (float position : positions(cursor, shiftDown(), cutCount))
            draw.invoke(tool, state, edges, position);
    }

    public static void commit(Object tool, Object state) throws ReflectiveOperationException {
        Object hit = tool.getClass().getField("goto").get(tool);
        Object target = hit.getClass().getField("strictfp").get(hit);
        Object edge = target.getClass().getMethod("return").invoke(target);
        Object point = hit.getClass().getField("instanceof").get(hit);
        Object ops = state.getClass().getField("volatile").get(state);
        Object finder = ops.getClass().getField("default").get(ops);
        var ring = ring(finder, edge);
        float cursor = (float) edge.getClass().getMethod("abstract", edge.getClass(), point.getClass()).invoke(edge,null,point);
        var selected = cut(ops, state.getClass().getField("new").get(state), edge, ring,
                positions(cursor, shiftDown(), cutCount));
        tool.getClass().getMethod("continue").invoke(tool);
        var mode = Class.forName("653947343");
        state.getClass().getMethod("break", mode).invoke(state,mode.getField("Edge").get(null));
        state.getClass().getMethod("goto").invoke(state);
        state.getClass().getMethod("assert", Collection.class).invoke(state,selected);
    }

    static Collection<?> ring(Object finder, Object edge) throws ReflectiveOperationException {
        // The native ABI has another short(edge) overload returning a list of sets.
        for (Method method : finder.getClass().getMethods()) {
            if (method.getReturnType()==Collection.class && method.getName().equals("short") &&
                    java.util.Arrays.equals(method.getParameterTypes(),new Class<?>[]{edge.getClass()}))
                return (Collection<?>)method.invoke(finder,edge);
        }
        throw new NoSuchMethodException("Missing native ring finder");
    }

    static List<Object> cut(Object ops, Object mesh, Object reference, Collection<?> ring, float[] positions)
            throws ReflectiveOperationException {
        Object cutter = ops.getClass().getField("byte").get(ops);
        var cutterType = cutter.getClass();
        var ordered = (List<?>) cutterType.getMethod("do", Collection.class).invoke(null, ring);
        if (ordered.isEmpty()) return List.of();
        var edgeType = reference.getClass();
        Method interpolate = edgeType.getMethod("do",edgeType,float.class);
        var vector = interpolate.getReturnType();
        var vertexAt = mesh.getClass().getMethod("catch",vector);
        var vertex = vertexAt.getReturnType();
        var edgeAt = mesh.getClass().getMethod("default",vertex,vertex);
        var split = cutterType.getMethod("native",List.class);
        // Keep the original edge directions for every cut. A split can replace edges in the live mesh.
        var paths = new ArrayList<List<Object>>();
        for (float fraction : positions) {
            var path = new ArrayList<Object>(ordered.size()+1);
            for (Object edge : ordered) path.add(interpolate.invoke(edge,reference,fraction));
            path.add(path.get(0));
            paths.add(path);
        }
        var selected = new java.util.LinkedHashSet<Object>();
        for (var path : paths) {
            split.invoke(cutter,path);
            for (int i=1;i<path.size();i++) {
                Object from=vertexAt.invoke(mesh,path.get(i-1)), to=vertexAt.invoke(mesh,path.get(i));
                if (from==null || to==null || from==to) continue;
                Object edge=edgeAt.invoke(mesh,from,to);
                if (edge!=null) selected.add(edge);
            }
        }
        return List.copyOf(selected);
    }
}
