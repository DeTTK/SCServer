package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Puts {@link NewYearTab} in front of the season pass in the game menu and finds the pictures of this year. */
final class NewYearTabTransformer implements ClassFileTransformer {
    private static final String MENU = "1589113048", SEASON = "896567887", ROW = "1819258182", FILES = "1198595589", PLACE = "779455578";

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!MENU.equals(name) && !FILES.equals(name)) return null;
        try {
            return MENU.equals(name) ? patch(bytes) : pictures(bytes);
        } catch (Throwable error) {
            System.err.println("[New Year tab] FAILED: " + error);
            return null; // keep the original class
        }
    }

    static byte[] patch(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        for (MethodNode method : node.methods) {
            AbstractInsnNode[] code = method.instructions.toArray();
            for (int i = 0; i < code.length; i++) {
                if (!(code[i] instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC || !call.owner.equals(SEASON)
                        || !call.name.equals("else") || !call.desc.equals("()L" + SEASON + ";") || !usesPass(code, i)) continue;
                var tab = new InsnList();
                tab.add(new VarInsnNode(Opcodes.ALOAD, 0));
                tab.add(new VarInsnNode(Opcodes.ALOAD, row(code, i)));
                tab.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "gamecompat/NewYearTab", "add", "(Ljava/lang/Object;Ljava/lang/Object;)V", false));
                method.instructions.insertBefore(call, tab);
                edits++;
            }
        }
        if (edits != 1) throw new IllegalStateException("menu changed: " + edits);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** The first thing that happens when a file of the game is opened. */
    static byte[] pictures(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        for (MethodNode method : node.methods) {
            if (!method.name.equals("final") || !method.desc.equals("(L" + PLACE + ";)Ljava/io/InputStream;")) continue;
            var start = new InsnList();
            start.add(new VarInsnNode(Opcodes.ALOAD, 0));
            start.add(new VarInsnNode(Opcodes.ALOAD, 0));
            start.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, PLACE, "continue", "()Ljava/lang/String;", false));
            start.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "gamecompat/NewYearTab", "picture", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false));
            start.add(new TypeInsnNode(Opcodes.CHECKCAST, PLACE));
            start.add(new VarInsnNode(Opcodes.ASTORE, 0));
            method.instructions.insert(start);
            edits++;
        }
        if (edits != 1) throw new IllegalStateException("files changed: " + edits);
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    /** The season pass button follows within the next instructions. */
    private static boolean usesPass(AbstractInsnNode[] code, int at) {
        for (int i = at; i < Math.min(code.length, at + 45); i++)
            if (code[i] instanceof MethodInsnNode call && call.owner.equals(MENU) && call.name.equals("switch") && call.desc.startsWith("(L" + SEASON + ";Z)")) return true;
        return false;
    }

    /** Local variable of the row the buttons are added to. */
    private static int row(AbstractInsnNode[] code, int at) {
        for (int i = at; i > 0; i--)
            if (code[i] instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) {
                for (int back = i; back > Math.max(0, i - 4); back--)
                    if (code[back] instanceof TypeInsnNode cast && cast.desc.equals(ROW) || code[back] instanceof MethodInsnNode made && made.desc.endsWith(")L" + ROW + ";")) return store.var;
            }
        throw new IllegalStateException("menu row not found");
    }
}
