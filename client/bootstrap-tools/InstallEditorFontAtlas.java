import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallEditorFontAtlas implements Opcodes {
    public static void main(String[] args) throws Exception {
        String editor = "976516049";
        try (JarFile game = new JarFile(args[1])) {
            var reader = new ClassReader(game.getInputStream(game.getJarEntry(editor + ".class")));
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] hooks = {0, 0};
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] errors) {
                    var out = super.visitMethod(access, name, descriptor, signature, errors);
                    if (!descriptor.equals("()V") || (!name.equals("throw") && !name.equals("char"))) return out;
                    return new MethodVisitor(ASM9, out) {
                        @Override public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean itf) {
                            if (name.equals("throw") && owner.equals("imgui/ImGui") && method.equals("newFrame") && desc.equals("()V")) {
                                visitVarInsn(ALOAD, 0);
                                visitFieldInsn(GETFIELD, editor, "else", "L1766639245;");
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/EditorFontAtlas", "ensure", "(Ljava/lang/Object;)V", false);
                                hooks[0]++;
                            }
                            if (name.equals("char") && owner.equals("imgui/ImFont") && method.equals("destroy") && desc.equals("()V")) {
                                // The atlas owns fonts returned by addFontFromMemoryTTF.
                                visitInsn(POP);
                                hooks[1]++;
                                return;
                            }
                            super.visitMethodInsn(opcode, owner, method, desc, itf);
                        }
                    };
                }
            }, 0);
            if (hooks[0] != 1 || hooks[1] != 3) throw new IllegalStateException("Scene editor font ABI changed");
            Files.write(Path.of(args[0], editor + ".class"), writer.toByteArray());
        }
    }
}
