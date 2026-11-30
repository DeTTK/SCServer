package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.HexFormat;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Keep the scene UUID index and the native component registry on the same object instance. */
public final class SceneLifecycleTransformer implements ClassFileTransformer, Opcodes {
    private static final String FOREST = "493563411";
    private static final String SCENE = "1886271463";
    private static final String BASE = "1cf702707b7a8f0daf928fd9a72f1750a68f15cf2ecc98926814513db093bda5";
    private static final String REMOVE = "(L1886271463;Z)V";
    private static final int FIRST_SCENE_HANDLE = 1 << 30;

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] original) {
        if (!FOREST.equals(name)) return null;
        try {
            if (!BASE.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original))))
                throw new IllegalStateException("unrecognized scene forest");
            var node = new ClassNode();
            new ClassReader(original).accept(node, 0);
            int edits = 0;
            for (var method : node.methods) {
                if (method.name.equals("enum") && method.desc.equals("(L200241649;L1886271463;Z)V")) {
                    inject(method, 2, 4, true);
                    edits++;
                } else if (method.name.equals("for") && method.desc.equals(REMOVE)) {
                    inject(method, 1, 3, false);
                    edits++;
                }
            }
            if (edits != 2) throw new IllegalStateException("scene lifecycle seams: " + edits);
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            System.err.println("[Scene Editor] Installed native scene replacement ordering");
            return writer.toByteArray();
        } catch (Exception error) {
            System.err.println("[Scene Editor] Scene replacement ordering unavailable: " + error);
            return null;
        }
    }

    private static void inject(MethodNode method, int incoming, int current, boolean adding) {
        var code = new InsnList();
        var resume = new LabelNode();
        code.add(new VarInsnNode(ALOAD, incoming));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, SCENE, "assert", "()I", false));
        code.add(new LdcInsnNode(FIRST_SCENE_HANDLE));
        code.add(new JumpInsnNode(IF_ICMPLT, resume));
        code.add(new VarInsnNode(ALOAD, 0));
        code.add(new FieldInsnNode(GETFIELD, FOREST, "import", "Ljava/util/Map;"));
        code.add(new VarInsnNode(ALOAD, incoming));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, SCENE, "const", "()Ljava/util/UUID;", false));
        code.add(new MethodInsnNode(INVOKEINTERFACE, "java/util/Map", "get", "(Ljava/lang/Object;)Ljava/lang/Object;", true));
        code.add(new TypeInsnNode(CHECKCAST, SCENE));
        code.add(new VarInsnNode(ASTORE, current));
        code.add(new VarInsnNode(ALOAD, current));
        code.add(new JumpInsnNode(IFNULL, resume));
        code.add(new VarInsnNode(ALOAD, current));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, SCENE, "assert", "()I", false));
        code.add(new VarInsnNode(ALOAD, incoming));
        code.add(new MethodInsnNode(INVOKEVIRTUAL, SCENE, "assert", "()I", false));
        code.add(new JumpInsnNode(IF_ICMPNE, resume));
        code.add(new VarInsnNode(ALOAD, incoming));
        code.add(new VarInsnNode(ALOAD, current));
        if (adding) {
            var replace = new LabelNode();
            code.add(new JumpInsnNode(IF_ACMPNE, replace));
            code.add(new InsnNode(RETURN));
            code.add(replace);
            code.add(new FrameNode(F_APPEND, 1, new Object[]{SCENE}, 0, null));
            code.add(new VarInsnNode(ALOAD, 0));
            code.add(new VarInsnNode(ALOAD, current));
            code.add(new InsnNode(ICONST_1));
            code.add(new MethodInsnNode(INVOKEVIRTUAL, FOREST, "for", REMOVE, false));
            code.add(resume);
            code.add(new FrameNode(F_CHOP, 1, null, 0, null));
        } else {
            // A delayed removal for the old copy cannot remove the replacement.
            code.add(new JumpInsnNode(IF_ACMPEQ, resume));
            code.add(new InsnNode(RETURN));
            code.add(resume);
            code.add(new FrameNode(F_SAME, 0, null, 0, null));
        }
        method.instructions.insert(code);
    }
}
