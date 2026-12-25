package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Newer game data has NPC service types (e.g. "MODULES") that the client enum 1804509190 does not know; Enum.valueOf then
 * throws in a static initialiser and the client crashes. Redirects that call to {@link NpcServiceTypes#resolve}.
 * The class hash is checked first, so other builds are not patched.
 */
public final class NpcServiceTypeTransformer implements ClassFileTransformer {
    static final String READER = "1324233545", SERVICE = "1804509190";
    private static final String READER_SHA256 = "91d1a4f3b185fdeb7195ded81e3273d97543f552d9341732fc42ce63e12cf6c4";

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!READER.equals(name)) return null;
        try {
            byte[] original = bytes;
            if (loader != null) try (var input = loader.getResourceAsStream(name + ".class")) { if (input != null) original = input.readAllBytes(); }
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(original));
            if (!digest.equals(READER_SHA256)) { System.err.println("[NPC service types] reader changed, not patched: " + digest); return null; }
            byte[] patched = patch(bytes);
            System.err.println("[NPC service types] unknown NPC service types are now tolerated");
            return patched;
        } catch (Throwable error) {
            System.err.println("[NPC service types] FAILED: " + error);
            return null; // keep the original class
        }
    }

    static byte[] patch(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        String desc = "(Ljava/lang/String;)L" + SERVICE + ";";
        for (MethodNode method : node.methods)
            for (AbstractInsnNode insn : method.instructions.toArray())
                if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC
                        && call.owner.equals(SERVICE) && call.name.equals("valueOf") && call.desc.equals(desc)) {
                    // stack: [String] -> enum class -> resolve(String,Class)Object -> checkcast
                    InsnList replacement = new InsnList();
                    replacement.add(new LdcInsnNode(Type.getObjectType(SERVICE)));
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "gamecompat/NpcServiceTypes", "resolve",
                            "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false));
                    replacement.add(new TypeInsnNode(Opcodes.CHECKCAST, SERVICE));
                    method.instructions.insertBefore(call, replacement);
                    method.instructions.remove(call);
                    edits++;
                }
        if (edits != 1) throw new IllegalStateException("NPC service seam changed: " + edits);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }
}
