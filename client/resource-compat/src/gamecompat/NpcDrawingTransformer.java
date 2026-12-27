package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.Map;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/**
 * Two calls of the merged client that miss NPCs: their armour is looked up in the backpack slot (attribute 28 instead of 26),
 * and their pose (attribute 14) sets a flag that the animation graph no longer reads. The graph takes "npc_start_idle_anim"
 * from the flag it calls climbing.
 */
public final class NpcDrawingTransformer implements ClassFileTransformer {
    private record Seam(String sha256, String method, String desc, String owner, String from, String to, String call, int edits) {}
    static final String ARMOUR = "1619781176", POSE = "332253308";
    private static final Map<String, Seam> SEAMS = Map.of(
        ARMOUR, new Seam("ba28cf13bc61590131076b679f2646b2c26e7f56bc6e69700726fc22cc01b29c", "if", "()L211097523;", "1422788721", "continue", "for", "()L211097523;", 1),
        POSE, new Seam("f6e1d65e5286d79285fa4537555c2e8a0cb384e883b2628d77676b62f8026f30", "protected", "(L1739524891;)V", "578131936", "byte", "szFp_setClimbing", "(Z)V", 2));

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        Seam seam = name == null ? null : SEAMS.get(name);
        if (seam == null) return null;
        try {
            byte[] original = bytes;
            if (loader != null) try (var input = loader.getResourceAsStream(name + ".class")) { if (input != null) original = input.readAllBytes(); }
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(original));
            if (!digest.equals(seam.sha256)) { System.err.println("[NPC drawing] class changed, not patched: " + name + " " + digest); return null; }
            byte[] patched = patch(bytes, seam);
            System.err.println("[NPC drawing] " + (name.equals(ARMOUR) ? "armour" : "poses") + " of NPCs repaired");
            return patched;
        } catch (Throwable error) {
            System.err.println("[NPC drawing] FAILED: " + name + " " + error);
            return null;
        }
    }

    private static byte[] patch(byte[] bytes, Seam seam) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        int edits = 0;
        for (MethodNode method : node.methods)
            if (method.name.equals(seam.method) && method.desc.equals(seam.desc))
                for (AbstractInsnNode insn : method.instructions)
                    if (insn instanceof MethodInsnNode call && call.owner.equals(seam.owner) && call.name.equals(seam.from) && call.desc.equals(seam.call)) {
                        call.name = seam.to;
                        edits++;
                    }
        if (edits != seam.edits) throw new IllegalStateException("seam changed: " + edits);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }
}
