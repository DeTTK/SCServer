package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;

/** Preserve the native inventory widget and its threshold, tooltip and fill calculations. */
final class InventoryWeightTransformer implements ClassFileTransformer, Opcodes {
    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                      ProtectionDomain domain, byte[] input) {
        if (!"962839839".equals(name)) return null;
        ClassReader reader = new ClassReader(input);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String method, String desc, String sig, String[] errors) {
                return new MethodVisitor(ASM9, super.visitMethod(access, method, desc, sig, errors)) {
                    @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                        if (op == INVOKEVIRTUAL && owner.equals("1409908300") && desc.equals("()F")
                                && (name.equals("char") || name.equals("short"))) {
                            super.visitInsn(DUP);
                            super.visitMethodInsn(op, owner, name, desc, itf);
                            super.visitMethodInsn(INVOKESTATIC, "gamecompat/InventoryWeightView",
                                    name.equals("char") ? "current" : "maximum", "(Ljava/lang/Object;F)F", false);
                        } else super.visitMethodInsn(op, owner, name, desc, itf);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
