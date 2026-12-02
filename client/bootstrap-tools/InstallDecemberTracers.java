import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberTracers implements Opcodes {
    private static final String SETTINGS="1546247182", CHOICE="812797379", SHOTS="589727557";
    private static final String FIELD="bscpTracerVisibility";
    public static void main(String[] args) throws Exception {
        try(var game=new JarFile(args[1])) {
            for(String owner:new String[]{SETTINGS,SHOTS}) {
                var in=new ClassReader(game.getInputStream(game.getJarEntry(owner+".class")));
                var out=new ClassWriter(in,ClassWriter.COMPUTE_MAXS);int[] hits={0};
                in.accept(new ClassVisitor(ASM9,out) {
                    @Override public MethodVisitor visitMethod(int a,String n,String d,String s,String[] e) {
                        var next=super.visitMethod(a,n,d,s,e);
                        if(owner.equals(SETTINGS)&&n.equals("final")&&d.equals("()V"))return new MethodVisitor(ASM9,next) {
                            @Override public void visitFieldInsn(int op,String host,String field,String desc) {
                                super.visitFieldInsn(op,host,field,desc);
                                if(op!=PUTSTATIC||!host.equals(SETTINGS)||!field.equals("ak")||!desc.equals("L812797379;"))return;
                                visitTypeInsn(NEW,CHOICE);visitInsn(DUP);visitLdcInsn("tracers_visibility");
                                super.visitFieldInsn(GETSTATIC,"181514757","VIDEO_EFFECTS","L181514757;");
                                visitInsn(ICONST_0);visitInsn(ICONST_3);visitTypeInsn(ANEWARRAY,"595713561");
                                String[] modes={"all","own_only","none"};
                                for(int i=0;i<modes.length;i++){
                                    visitInsn(DUP);visitLdcInsn(i);visitLdcInsn("general.options.tracers_visibility."+modes[i]);
                                    visitMethodInsn(INVOKESTATIC,"1074092844","char","(Ljava/lang/String;)L566165616;",false);visitInsn(AASTORE);
                                }
                                visitMethodInsn(INVOKESPECIAL,CHOICE,"<init>","(Ljava/lang/String;L181514757;I[L595713561;)V",false);
                                visitMethodInsn(INVOKEVIRTUAL,CHOICE,"int","()L812797379;",false);
                                super.visitFieldInsn(PUTSTATIC,SETTINGS,FIELD,"L812797379;");hits[0]++;
                            }
                        };
                        if(owner.equals(SHOTS)&&n.equals("synchronized")&&d.equals("(L1217489680;L1341358987;L153304200;L153304200;)V"))return new MethodVisitor(ASM9,next) {
                            @Override public void visitCode() {
                                super.visitCode();
                                visitFieldInsn(GETSTATIC,SETTINGS,FIELD,"L812797379;");
                                visitMethodInsn(INVOKEVIRTUAL,CHOICE,"goto","()I",false);
                                visitVarInsn(ALOAD,1);
                                visitMethodInsn(INVOKESTATIC,"1402131154","try","()L1402131154;",false);
                                visitMethodInsn(INVOKEVIRTUAL,"1402131154","throws","()L961798934;",false);
                                visitMethodInsn(INVOKESTATIC,"sz/compat/TracerVisibility","visible","(ILjava/lang/Object;Ljava/lang/Object;)Z",false);
                                var visible=new Label();visitJumpInsn(IFNE,visible);visitInsn(RETURN);
                                visitLabel(visible);visitFrame(F_SAME,0,null,0,null);hits[0]++;
                            }
                        };
                        return next;
                    }
                    @Override public void visitEnd() {
                        if(owner.equals(SETTINGS))visitField(ACC_PUBLIC|ACC_STATIC,FIELD,"L812797379;",null,null).visitEnd();
                        super.visitEnd();
                    }
                },0);
                if(hits[0]!=1)throw new IllegalStateException("Tracer ABI changed "+owner);
                Files.write(Path.of(args[0],owner+".class"),out.toByteArray());
            }
        }
    }
}
