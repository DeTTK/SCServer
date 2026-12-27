package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Passes the shader texts of the armour hook ("part_clipping") through {@link ArmorClipping#source}. */
public final class ArmorClippingTransformer implements ClassFileTransformer {
    static final String HOOK = "1592278890", FILES = "1682684464";
    private static final String HOOK_SHA256 = "ad078c06b31f667853141c6b2acfea5632412dcb0089f0f4653b7167f1331c23";

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!HOOK.equals(name)) return null;
        try {
            byte[] original = bytes;
            if (loader != null) try (var input = loader.getResourceAsStream(name + ".class")) { if (input != null) original = input.readAllBytes(); }
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(original));
            if (!digest.equals(HOOK_SHA256)) { System.err.println("[Armour clipping] hook changed, not patched: " + digest); return null; }
            byte[] patched = patch(bytes);
            System.err.println("[Armour clipping] newer armour shaders are adapted");
            return patched;
        } catch (Throwable error) {
            System.err.println("[Armour clipping] FAILED: " + error);
            return null;
        }
    }

    static byte[] patch(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        String desc = "(Ljava/lang/String;)Ljava/lang/String;";
        for (MethodNode method : node.methods)
            for (AbstractInsnNode insn : method.instructions.toArray())
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                        && call.owner.equals(FILES) && call.name.equals("const") && call.desc.equals(desc)) {
                    method.instructions.insert(call, new MethodInsnNode(Opcodes.INVOKESTATIC, "gamecompat/ArmorClipping", "source", desc, false));
                    edits++;
                }
        if (edits != 4) throw new IllegalStateException("Armour hook seam changed: " + edits);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }
}
