import java.nio.file.*;
import org.objectweb.asm.*;

/** Preserve PushFont/PopFont balance when an editor requests a font not yet built into its atlas. */
public final class InstallEditorFontGuard implements Opcodes {
    public static void main(String[] args) throws Exception {
        Path path = Path.of(args[0]);
        ClassReader reader = new ClassReader(Files.readAllBytes(path));
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] hooks = {0};
        reader.accept(new ClassVisitor(ASM9, writer) {
            public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                var out = super.visitMethod(a,n,d,s,e);
                if (!n.equals("pushFont") || !d.equals("(Limgui/ImFont;)V")) return out;
                hooks[0]++;
                return new MethodVisitor(ASM9,out) {
                    public void visitCode() {
                        super.visitCode();
                        Label fallback = new Label(), ready = new Label();
                        visitVarInsn(ALOAD,0);
                        visitJumpInsn(IFNULL,fallback);
                        visitVarInsn(ALOAD,0);
                        visitMethodInsn(INVOKEVIRTUAL,"imgui/ImFont","isValidPtr","()Z",false);
                        visitJumpInsn(IFEQ,fallback);
                        visitVarInsn(ALOAD,0);
                        visitMethodInsn(INVOKEVIRTUAL,"imgui/ImFont","isLoaded","()Z",false);
                        visitJumpInsn(IFNE,ready);
                        visitLabel(fallback);
                        visitFrame(F_SAME,0,null,0,null);
                        visitMethodInsn(INVOKESTATIC,"imgui/ImGui","getFont","()Limgui/ImFont;",false);
                        visitVarInsn(ASTORE,0);
                        visitLabel(ready);
                        visitFrame(F_SAME,0,null,0,null);
                    }
                };
            }
        },0);
        if(hooks[0]!=1) throw new IllegalStateException("Pinned ImGui pushFont ABI changed");
        Files.write(path,writer.toByteArray());
    }
}
