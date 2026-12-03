import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

/** Reject an undrawable scene object before changing the chunk renderer transform. */
public final class InstallChunkObjectGuard implements Opcodes {
    public static void main(String[] args) throws Exception {
        String owner = "1129534474";
        try (JarFile game = new JarFile(args[1])) {
            ClassReader reader = new ClassReader(game.getInputStream(game.getJarEntry(owner+".class")));
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] hooks = {0};
            reader.accept(new ClassVisitor(ASM9, writer) {
                public MethodVisitor visitMethod(int a,String n,String d,String s,String[] e) {
                    var out = super.visitMethod(a,n,d,s,e);
                    if (!n.equals("char") || !d.equals("(L1886271463;L447252483;L1987590071;L1199554295;L463107829;L1596173232;I)I")) return out;
                    return new MethodVisitor(ASM9,out) {
                        public void visitCode() {
                            super.visitCode();
                            Label draw = new Label(), skip = new Label();
                            visitVarInsn(ALOAD,6);
                            visitJumpInsn(IFNONNULL,draw);
                            visitVarInsn(ALOAD,1);
                            visitFieldInsn(GETFIELD,"1886271463","class","L1814125595;");
                            visitFieldInsn(GETFIELD,"1814125595","e","[L1596173232;");
                            visitJumpInsn(IFNULL,skip);
                            visitVarInsn(ALOAD,1);
                            visitFieldInsn(GETFIELD,"1886271463","class","L1814125595;");
                            visitFieldInsn(GETFIELD,"1814125595","e","[L1596173232;");
                            visitInsn(ARRAYLENGTH);
                            visitJumpInsn(IFNE,draw);
                            visitLabel(skip);
                            visitFrame(F_SAME,0,null,0,null);
                            visitInsn(ICONST_0);
                            visitInsn(IRETURN);
                            visitLabel(draw);
                            visitFrame(F_SAME,0,null,0,null);
                            hooks[0]++;
                        }
                    };
                }
            },0);
            if(hooks[0]!=1) throw new IllegalStateException("Scene draw ABI changed");
            Files.write(Path.of(args[0],owner+".class"),writer.toByteArray());
        }
    }
}
