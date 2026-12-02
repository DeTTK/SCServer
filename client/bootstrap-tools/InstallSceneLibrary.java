import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallSceneLibrary implements Opcodes {
    public static void main(String[] args) throws Exception {
        String editor = "1540543037";
        try (JarFile game = new JarFile(args[1])) {
            var reader = new ClassReader(game.getInputStream(game.getJarEntry(editor + ".class")));
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] hooks = {0};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                    var next = super.visitMethod(a, n, d, s, e);
                    if (!n.equals("private") || !d.equals("()V")) return next;
                    return new MethodVisitor(ASM9, next) {
                        @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                            if (owner.equals("imgui/internal/ImGui") && name.equals("endMenu")) {
                                visitVarInsn(ALOAD, 0);
                                super.visitMethodInsn(INVOKEVIRTUAL, editor, "extends", "()L1254665047;", false);
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/SceneLibrary", "menu", "(Ljava/lang/Object;)V", false);
                                hooks[0]++;
                            }
                            super.visitMethodInsn(op, owner, name, desc, itf);
                        }
                    };
                }
            }, 0);
            if (hooks[0] != 1) throw new IllegalStateException("Scene editor menu ABI changed");
            Files.write(Path.of(args[0], editor + ".class"), writer.toByteArray());
        }
    }
}
