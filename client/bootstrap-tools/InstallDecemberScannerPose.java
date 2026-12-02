import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberScannerPose implements Opcodes {
    private static final String KIND="15590086", FACTORY="752781592", STACK="211097523", POSE="1207790824";
    public static void main(String[] args) throws Exception {
        try(var game=new JarFile(args[1])) {
            for(String owner:new String[]{KIND,FACTORY}) {
                var in=new ClassReader(game.getInputStream(game.getJarEntry(owner+".class")));
                var out=new ClassWriter(in,ClassWriter.COMPUTE_MAXS);int[] hits={0};
                in.accept(new ClassVisitor(ASM9,out) {
                    @Override public MethodVisitor visitMethod(int a,String n,String d,String s,String[] e) {
                        var next=super.visitMethod(a,n,d,s,e);
                        if(owner.equals(KIND)&&n.equals("native")&&d.equals("()[L15590086;")) {
                            return new MethodVisitor(ASM9,next) {
                                @Override public void visitIntInsn(int op,int v) {
                                    if(op==BIPUSH&&v==6){v=7;hits[0]++;}super.visitIntInsn(op,v);
                                }
                                @Override public void visitInsn(int op) {
                                    if(op==ARETURN) {
                                        visitInsn(DUP);super.visitIntInsn(BIPUSH,6);
                                        visitFieldInsn(GETSTATIC,KIND,"SCANNERS","L15590086;");super.visitInsn(AASTORE);hits[0]++;
                                    }
                                    super.visitInsn(op);
                                }
                            };
                        }
                        if(owner.equals(KIND)&&n.equals("<clinit>"))return new MethodVisitor(ASM9,next) {
                            @Override public void visitMethodInsn(int op,String host,String method,String desc,boolean itf) {
                                if(host.equals(KIND)&&method.equals("native")&&desc.equals("()[L15590086;")) {
                                    visitTypeInsn(NEW,KIND);visitInsn(DUP);visitLdcInsn("SCANNERS");visitIntInsn(BIPUSH,6);
                                    super.visitMethodInsn(INVOKESPECIAL,KIND,"<init>","(Ljava/lang/String;I)V",false);
                                    visitFieldInsn(PUTSTATIC,KIND,"SCANNERS","L15590086;");hits[0]++;
                                }
                                super.visitMethodInsn(op,host,method,desc,itf);
                            }
                        };
                        if(owner.equals(FACTORY)&&n.equals("private")&&d.equals("(L211097523;L45330075;ZZL200241649;)L1207790824;"))return new MethodVisitor(ASM9,next) {
                            @Override public void visitCode() {
                                super.visitCode();
                                var legacy=new Label();
                                visitVarInsn(ALOAD,1);visitJumpInsn(IFNULL,legacy);
                                visitVarInsn(ALOAD,1);visitMethodInsn(INVOKEVIRTUAL,STACK,"interface","()L1366800141;",false);
                                visitTypeInsn(INSTANCEOF,"35792436");visitJumpInsn(IFEQ,legacy);
                                visitTypeInsn(NEW,POSE);visitInsn(DUP);
                                visitVarInsn(ALOAD,1);visitMethodInsn(INVOKEVIRTUAL,STACK,"continue","()I",false);visitInsn(ICONST_0);
                                visitVarInsn(ALOAD,1);visitMethodInsn(INVOKEVIRTUAL,STACK,"goto","()Ljava/util/UUID;",false);
                                visitFieldInsn(GETSTATIC,KIND,"SCANNERS","L15590086;");visitLdcInsn("");
                                visitFieldInsn(GETSTATIC,"45330075","SECONDARY_0","L45330075;");
                                visitLdcInsn(.2f);visitLdcInsn(.2f);visitInsn(ICONST_0);
                                visitMethodInsn(INVOKESPECIAL,POSE,"<init>","(IILjava/util/UUID;L15590086;Ljava/lang/String;L45330075;FFZ)V",false);
                                visitInsn(DUP);visitVarInsn(ALOAD,1);visitMethodInsn(INVOKEVIRTUAL,POSE,"return","(L211097523;)V",false);
                                visitInsn(ARETURN);visitLabel(legacy);visitFrame(F_SAME,0,null,0,null);hits[0]++;
                            }
                        };
                        return next;
                    }
                    @Override public void visitEnd() {
                        if(owner.equals(KIND))visitField(ACC_ENUM|ACC_PUBLIC|ACC_STATIC|ACC_FINAL,"SCANNERS","L15590086;",null,null).visitEnd();
                        super.visitEnd();
                    }
                },0);
                if(hits[0]!=(owner.equals(KIND)?3:1))throw new IllegalStateException("Scanner animation ABI changed "+owner);
                Files.write(Path.of(args[0],owner+".class"),out.toByteArray());
            }
        }
    }
}
