import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberNbt implements Opcodes {
    public static void main(String[] args) throws Exception {
        String owner = "1553799403";
        try (JarFile game = new JarFile(args[1])) {
            ClassReader source = new ClassReader(game.getInputStream(game.getJarEntry(owner + ".class")));
            ClassWriter writer = new ClassWriter(source, ClassWriter.COMPUTE_MAXS);
            int[] edits = {0};
            source.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                    var next = super.visitMethod(access, name, desc, sig, errors);
                    if (!name.equals("if") || !desc.equals("(Ljava/io/DataInput;I)V")) return next;
                    return new MethodVisitor(ASM9, next) {
                        @Override public void visitMethodInsn(int op, String type, String method, String desc, boolean itf) {
                            if (op == INVOKESPECIAL && type.equals("java/util/ArrayList") && method.equals("<init>") && desc.equals("(I)V")) {
                                visitVarInsn(ALOAD, 0);
                                visitFieldInsn(GETFIELD, owner, "void", "B");
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/NbtListSize", "initialCapacity", "(IB)I", false);
                                edits[0]++;
                            }
                            super.visitMethodInsn(op, type, method, desc, itf);
                        }
                    };
                }
            }, 0);
            if (edits[0] != 1) throw new IllegalStateException("Unexpected legacy NBT list reader");
            Files.write(Path.of(args[0], owner + ".class"), writer.toByteArray());
        }
    }
}
