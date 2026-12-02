import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallGreyAlphaImage implements Opcodes {
    public static void main(String[] args) throws Exception {
        String owner = "417961209";
        try (JarFile game = new JarFile(args[1])) {
            var reader = new ClassReader(game.getInputStream(game.getJarEntry(owner + ".class")));
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] changes = {0};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                    var next = super.visitMethod(a, n, d, s, e);
                    if (!n.equals("void") || !d.equals("(Ljava/nio/ByteBuffer;L138230717;)V")) return next;
                    return new MethodVisitor(ASM9, next) {
                        boolean greyAlpha;
                        @Override public void visitLookupSwitchInsn(Label fallback, int[] keys, Label[] labels) {
                            greyAlpha = keys.length == 1 && keys[0] == 3;
                            super.visitLookupSwitchInsn(greyAlpha ? labels[0] : fallback, keys, labels);
                        }
                        @Override public void visitMethodInsn(int op, String host, String method, String desc, boolean itf) {
                            if (greyAlpha && host.equals(owner) && method.equals("double") && desc.equals("(Ljava/nio/ByteBuffer;[B)V")) {
                                visitVarInsn(ALOAD, 2);
                                visitVarInsn(ALOAD, 0);
                                visitFieldInsn(GETFIELD, owner, "native", "I");
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/GreyAlphaImage", "writeRow",
                                    "(Ljava/nio/ByteBuffer;[BLjava/lang/Enum;I)V", false);
                                visitInsn(POP); // receiver of the original row-copy call
                                greyAlpha = false;
                                changes[0]++;
                            } else super.visitMethodInsn(op, host, method, desc, itf);
                        }
                    };
                }
            }, 0);
            if (changes[0] != 1) throw new IllegalStateException("Grey-alpha decoder ABI changed");
            Files.write(Path.of(args[0], owner + ".class"), writer.toByteArray());
        }
    }
}
