package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** The stamina step applies the recovery bonus to losses and the use factor to gains; swap the two branches. */
final class StaminaTransformer implements ClassFileTransformer, Opcodes {
    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] input) {
        if (!"1960601713".equals(name)) return null;
        ClassNode node = new ClassNode();
        new ClassReader(input).accept(node, 0);
        int edits = 0;
        for (MethodNode method : node.methods) {
            if (!method.name.equals("strictfp") || !method.desc.equals("(FF)Z")) continue;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn.getOpcode() != IFGE || real(insn).getOpcode() != FCMPL || real(real(insn)).getOpcode() != FCONST_0) continue;
                if (!(real(real(real(insn))) instanceof VarInsnNode rate) || rate.getOpcode() != FLOAD || rate.var != 1) continue;
                ((JumpInsnNode) insn).setOpcode(IFLT);
                edits++;
            }
        }
        if (edits != 1) { System.err.println("[Game resource compatibility] stamina step changed: " + edits); return null; }
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
    private static AbstractInsnNode real(AbstractInsnNode at) {
        do at = at.getPrevious(); while (at.getOpcode() == NOP || at.getOpcode() < 0);
        return at;
    }
}
