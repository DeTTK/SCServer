import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

/** Tap the assembled sky passes, before the game unbinds their textures and fog uniforms. */
public final class InstallMapSky implements Opcodes {
    public static void main(String[] args) throws Exception {
        String sky = "1564151345";
        try (JarFile game = new JarFile(args[1])) {
            var reader = new ClassReader(game.getInputStream(game.getJarEntry(sky + ".class")));
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] hooks = {0, 0};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                    var out = super.visitMethod(access, name, desc, signature, errors);
                    if (!name.equals("static") || !desc.equals("(L648055939;L353488815;L1901576671;)V")) return out;
                    return new MethodVisitor(ASM9, out) {
                        @Override public void visitMethodInsn(int op, String owner, String method, String d, boolean itf) {
                            super.visitMethodInsn(op, owner, method, d, itf);
                            if (owner.equals(sky) && method.equals("implements") && d.equals("()V")) {
                                visitVarInsn(ALOAD, 0);
                                visitFieldInsn(GETFIELD, sky, "strictfp", "L1205613846;");
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/MapExportSky", "layer", "(Ljava/lang/Object;)V", false);
                                hooks[0]++;
                            }
                        }
                        @Override public void visitInsn(int op) {
                            if (op == RETURN) {
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/MapExportSky", "finish", "()V", false);
                                hooks[1]++;
                            }
                            super.visitInsn(op);
                        }
                    };
                }
            }, 0);
            if (hooks[0] != 2 || hooks[1] == 0) throw new IllegalStateException("Sky render ABI changed");
            Files.write(Path.of(args[0], sky + ".class"), writer.toByteArray());
        }
    }
}
