import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberHandbook implements Opcodes {
    private static final String META="933931918", READER="461724456", WINDOW="1765727798";
    private static final String HOOK="sz/compat/HandbookPreview", JSON="Lcom/google/gson/JsonObject;";
    private static final String WIDGET="(L1765727798;L269594104;L933931918;)V";

    public static void main(String[] args) throws Exception {
        Path out=Path.of(args[0]);
        try (JarFile game=new JarFile(args[1])) {
            for(String owner:new String[]{META,READER,WINDOW}) {
                var reader=new ClassReader(game.getInputStream(game.getJarEntry(owner+".class")));
                var writer=new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
                int[] changes={0};
                reader.accept(new ClassVisitor(ASM9,writer) {
                    @Override public MethodVisitor visitMethod(int a,String n,String d,String s,String[] e) {
                        var next=super.visitMethod(a,n,d,s,e);
                        boolean parse=owner.equals(READER)&&n.equals("new")&&d.equals("(Ljava/lang/String;)L657364174;");
                        boolean render=owner.equals(WINDOW)&&n.equals("void")&&d.equals("(L1720552298;)L272165572;");
                        if(!parse&&!render)return next;
                        return new MethodVisitor(ASM9,next) {
                            int objectReads=0;
                            @Override public void visitMethodInsn(int op,String host,String method,String desc,boolean itf) {
                                if(parse&&host.equals("com/google/gson/JsonObject")) {
                                    if(method.equals("getAsJsonArray")&&desc.startsWith("(Ljava/lang/String;)")) {
                                        super.visitMethodInsn(INVOKESTATIC,HOOK,"images","("+JSON+"Ljava/lang/String;)Lcom/google/gson/JsonArray;",false);
                                        changes[0]++;return;
                                    }
                                    if(method.equals("getAsJsonObject")&&desc.startsWith("(Ljava/lang/String;)")&&objectReads++==0) {
                                        super.visitMethodInsn(INVOKESTATIC,HOOK,"model","("+JSON+"Ljava/lang/String;)"+JSON,false);
                                        changes[0]++;return;
                                    }
                                }
                                super.visitMethodInsn(op,host,method,desc,itf);
                                if(parse&&host.equals(META)&&method.equals("<init>")) {
                                    visitInsn(DUP);visitVarInsn(ALOAD,6);
                                    super.visitMethodInsn(INVOKESTATIC,"BscpHandbookItem","resolve","("+JSON+")Ljava/lang/Integer;",false);
                                    visitFieldInsn(PUTFIELD,META,"bscpItemPreview","Ljava/lang/Integer;");changes[0]++;
                                }
                                if(render&&host.equals(META)&&method.equals("void")&&desc.equals("()L428579421;")) {
                                    visitVarInsn(ALOAD,0);visitVarInsn(ALOAD,2);visitVarInsn(ALOAD,3);
                                    super.visitMethodInsn(INVOKEVIRTUAL,"230789809","do","()L933931918;",false);
                                    super.visitMethodInsn(INVOKESTATIC,"BscpHandbookItem","render",WIDGET,false);changes[0]++;
                                }
                            }
                        };
                    }
                    @Override public void visitEnd() {
                        if(owner.equals(META)) {visitField(ACC_PUBLIC,"bscpItemPreview","Ljava/lang/Integer;",null,null).visitEnd();changes[0]++;}
                        super.visitEnd();
                    }
                },0);
                if(changes[0]!=(owner.equals(READER)?3:1))throw new IllegalStateException("Handbook ABI changed: "+owner);
                Files.write(out.resolve(owner+".class"),writer.toByteArray());
            }
        }
        // Render through the same native item-stack preview factory as the local item handbook.
        var w=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);
        w.visit(V17,ACC_PUBLIC|ACC_FINAL,"BscpHandbookItem",null,"java/lang/Object",null);
        var resolve=w.visitMethod(ACC_PUBLIC|ACC_STATIC,"resolve","("+JSON+")Ljava/lang/Integer;",null,null);
        var absent=new Label();
        resolve.visitCode();
        resolve.visitVarInsn(ALOAD,0);
        resolve.visitMethodInsn(INVOKESTATIC,HOOK,"itemKey","("+JSON+")Ljava/lang/String;",false);
        resolve.visitVarInsn(ASTORE,1);
        resolve.visitVarInsn(ALOAD,1);
        resolve.visitJumpInsn(IFNULL,absent);
        resolve.visitVarInsn(ALOAD,1);
        resolve.visitMethodInsn(INVOKESTATIC,"313873871","float","(Ljava/lang/String;)Ljava/lang/Integer;",false);
        resolve.visitInsn(ARETURN);
        resolve.visitLabel(absent);
        resolve.visitInsn(ACONST_NULL);
        resolve.visitInsn(ARETURN);
        resolve.visitMaxs(0,0);
        resolve.visitEnd();
        var m=w.visitMethod(ACC_PUBLIC|ACC_STATIC,"render",WIDGET,null,null);
        var end=new Label();m.visitCode();
        m.visitVarInsn(ALOAD,2);m.visitFieldInsn(GETFIELD,META,"bscpItemPreview","Ljava/lang/Integer;");m.visitVarInsn(ASTORE,3);
        m.visitVarInsn(ALOAD,3);m.visitJumpInsn(IFNULL,end);
        m.visitVarInsn(ALOAD,3);m.visitMethodInsn(INVOKEVIRTUAL,"java/lang/Integer","intValue","()I",false);m.visitVarInsn(ISTORE,4);
        m.visitVarInsn(ILOAD,4);m.visitJumpInsn(IFLT,end);
        m.visitVarInsn(ILOAD,4);m.visitFieldInsn(GETSTATIC,"1366800141","import","[L1366800141;");m.visitInsn(ARRAYLENGTH);m.visitJumpInsn(IF_ICMPGE,end);
        m.visitFieldInsn(GETSTATIC,"1366800141","import","[L1366800141;");m.visitVarInsn(ILOAD,4);m.visitInsn(AALOAD);m.visitVarInsn(ASTORE,5);
        m.visitVarInsn(ALOAD,5);m.visitJumpInsn(IFNULL,end);
        m.visitVarInsn(ALOAD,0);m.visitFieldInsn(GETFIELD,WINDOW,"new","L1222473535;");
        m.visitTypeInsn(NEW,"211097523");m.visitInsn(DUP);m.visitVarInsn(ALOAD,5);m.visitInsn(ICONST_1);
        m.visitMethodInsn(INVOKESPECIAL,"211097523","<init>","(L1366800141;I)V",false);
        m.visitMethodInsn(INVOKESTATIC,"1119670580","this","(L1222473535;L211097523;)L553905406;",false);m.visitVarInsn(ASTORE,6);
        m.visitVarInsn(ALOAD,6);m.visitJumpInsn(IFNULL,end);
        m.visitVarInsn(ALOAD,0);m.visitVarInsn(ALOAD,6);m.visitVarInsn(ALOAD,5);
        m.visitMethodInsn(INVOKEVIRTUAL,WINDOW,"throw","(L553905406;L1366800141;)V",false);
        m.visitVarInsn(ALOAD,1);m.visitVarInsn(ALOAD,6);m.visitLdcInsn(480);
        m.visitMethodInsn(INVOKEVIRTUAL,"36549396","strictfp","(I)L36549396;",false);
        m.visitMethodInsn(INVOKEVIRTUAL,"269594104","try","(L36549396;)L1235189211;",false);m.visitInsn(POP);
        m.visitLabel(end);m.visitInsn(RETURN);m.visitMaxs(0,0);m.visitEnd();w.visitEnd();
        Files.write(out.resolve("BscpHandbookItem.class"),w.toByteArray());
    }
}
