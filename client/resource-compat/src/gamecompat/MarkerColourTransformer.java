package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Dens and camps in the world are always white in the Java client; use the colour of their map icon. */
final class MarkerColourTransformer implements ClassFileTransformer {
    private static final String WAYPOINT = "1925407974", MARKER = "1957822076", LOOK = "859236069";

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!WAYPOINT.equals(name)) return null;
        try {
            return patch(bytes);
        } catch (Throwable error) {
            System.err.println("[Marker colour] FAILED: " + error);
            return null; // keep the original class
        }
    }

    static byte[] patch(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        for (MethodNode method : node.methods) {
            if (!method.name.equals("class") || !method.desc.equals("()I")) continue;
            var code = new InsnList();
            var gone = new LabelNode();
            code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, WAYPOINT, "import", "()L" + MARKER + ";", false));
            code.add(new VarInsnNode(Opcodes.ASTORE, 1));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new JumpInsnNode(Opcodes.IFNULL, gone));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, MARKER, "finally", "L" + LOOK + ";"));
            code.add(new FieldInsnNode(Opcodes.GETFIELD, LOOK, "import", "I"));
            code.add(new InsnNode(Opcodes.IRETURN));
            code.add(gone);
            code.add(new FrameNode(Opcodes.F_APPEND, 1, new Object[] {MARKER}, 0, null));
            code.add(new InsnNode(Opcodes.ICONST_M1));
            code.add(new InsnNode(Opcodes.IRETURN));
            method.instructions = code;
            method.tryCatchBlocks.clear();
            if (method.localVariables != null) method.localVariables.clear();
            method.maxStack = 1; method.maxLocals = 2;
            edits++;
        }
        if (edits != 1) throw new IllegalStateException("marker changed: " + edits);
        var writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
