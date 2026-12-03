package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;

/** Preserve the server's weight packet when equipment refreshes the local capacity. */
final class InventoryWeightTransformer implements ClassFileTransformer, Opcodes {
    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type,
                                      ProtectionDomain domain, byte[] input) {
        if (!"1409908300".equals(name)) return null;
        ClassReader reader = new ClassReader(input);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String method, String desc, String sig, String[] errors) {
                var out = super.visitMethod(access, method, desc, sig, errors);
                boolean packet = method.equals("class") && desc.equals("(FFFZ)V");
                boolean refresh = method.equals("transient") && desc.equals("()V");
                if (!packet && !refresh) return out;
                return new MethodVisitor(ASM9, out) {
                    @Override public void visitFieldInsn(int op, String owner, String field, String descriptor) {
                        if (op == PUTFIELD && owner.equals("1409908300") && field.equals("b") && descriptor.equals("F")) {
                            if (packet) {
                                super.visitInsn(DUP2);
                                super.visitMethodInsn(INVOKESTATIC, "gamecompat/InventoryWeightView", "received", "(Ljava/lang/Object;F)V", false);
                            } else {
                                super.visitInsn(DUP2);
                                super.visitMethodInsn(INVOKESTATIC, "gamecompat/InventoryWeightView", "maximum", "(Ljava/lang/Object;F)F", false);
                                super.visitInsn(SWAP);
                                super.visitInsn(POP);
                            }
                        }
                        super.visitFieldInsn(op, owner, field, descriptor);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }
}
