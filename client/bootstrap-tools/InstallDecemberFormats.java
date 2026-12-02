import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberFormats implements Opcodes {
    private static final String OWNER = "701021433";
    private static final String TYPE = "L" + OWNER + ";";
    private record Format(String name, int internal, int external, int scalar, int bytes) {}
    private static final Format[] ADDED = {
        new Format("BC7", 36492, 6408, 5121, 16),
        new Format("BC6H_UF16", 36495, 6407, 5131, 16),
        new Format("BC6H_SF16", 36494, 6407, 5131, 16),
        new Format("DXN_X_SIGNED", 36284, 8194, 5120, 8),
        new Format("DXN_XY_SIGNED", 36286, 33319, 5120, 16)
    };

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        try (JarFile game = new JarFile(args[1])) {
            ClassReader source = new ClassReader(game.getInputStream(game.getJarEntry(OWNER + ".class")));
            ClassWriter writer = new ClassWriter(source, ClassWriter.COMPUTE_MAXS);
            int[] edits = {0};
            source.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                    var next = super.visitMethod(access, name, desc, sig, errors);
                    if (!name.equals("<clinit>")) return next;
                    return new MethodVisitor(ASM9, next) {
                        @Override public void visitFieldInsn(int op, String owner, String field, String desc) {
                            if (op == PUTSTATIC && owner.equals(OWNER) && field.equals("$VALUES") && desc.equals("[" + TYPE)) {
                                // Keep legacy ordinals: packet and switch consumers may depend on them.
                                visitInsn(DUP);
                                visitInsn(ARRAYLENGTH);
                                visitLdcInsn(ADDED.length);
                                visitInsn(IADD);
                                visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "copyOf", "([Ljava/lang/Object;I)[Ljava/lang/Object;", false);
                                visitTypeInsn(CHECKCAST, "[" + TYPE);
                                for (int i = 0; i < ADDED.length; i++) {
                                    Format f = ADDED[i];
                                    visitInsn(DUP);
                                    visitInsn(DUP);
                                    visitInsn(ARRAYLENGTH);
                                    visitLdcInsn(ADDED.length - i);
                                    visitInsn(ISUB);
                                    visitInsn(DUP);
                                    visitVarInsn(ISTORE, 0);
                                    visitTypeInsn(NEW, OWNER);
                                    visitInsn(DUP);
                                    visitLdcInsn(f.name());
                                    // The element index is also the new enum constant's ordinal.
                                    visitVarInsn(ILOAD, 0);
                                    visitLdcInsn(f.internal()); visitLdcInsn(f.external()); visitLdcInsn(f.scalar());
                                    visitInsn(ICONST_1); visitInsn(ICONST_4); visitInsn(ICONST_4); visitLdcInsn(f.bytes());
                                    visitMethodInsn(INVOKESPECIAL, OWNER, "<init>", "(Ljava/lang/String;IIIIZIII)V", false);
                                    visitInsn(DUP);
                                    super.visitFieldInsn(PUTSTATIC, OWNER, f.name(), TYPE);
                                    visitInsn(AASTORE);
                                }
                                edits[0]++;
                            }
                            super.visitFieldInsn(op, owner, field, desc);
                        }
                    };
                }
                @Override public void visitEnd() {
                    for (Format f : ADDED) visitField(ACC_PUBLIC | ACC_STATIC | ACC_FINAL | ACC_ENUM, f.name(), TYPE, null, null).visitEnd();
                    super.visitEnd();
                }
            }, 0);
            if (edits[0] != 1) throw new IllegalStateException("Unexpected legacy texture enum initializer");
            Files.write(output.resolve(OWNER + ".class"), writer.toByteArray());
        }
    }
}
