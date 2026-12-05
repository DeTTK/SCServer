package bscp.items;

import org.objectweb.asm.*;

/** Adapts the OTS score token to the supported runtime's configurable item base. */
public final class TreeScoreTokenFactory implements Opcodes {
    public static final String TYPE = "newyear/tree_score_token";
    public static final String NAME = "bscp.items.TreeScoreToken";
    private static final String ITEM = NAME.replace('.', '/');
    private static final String BASE = "895541180";
    private static final String DESCRIPTOR = "1422486348";

    private TreeScoreTokenFactory() {}

    public static byte[] generate() {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_PUBLIC | ACC_FINAL, ITEM, null, BASE, null);
        writer.visitField(ACC_PUBLIC | ACC_FINAL, "amount", "I", null, null).visitEnd();
        writer.visitField(ACC_PUBLIC | ACC_FINAL, "autoConvertOnSafezone", "Z", null, null).visitEnd();

        var ctor = writer.visitMethod(ACC_PUBLIC, "<init>", "(L" + DESCRIPTOR + ";)V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitLdcInsn("customitems");
        ctor.visitIntInsn(SIPUSH, 10000);
        ctor.visitMethodInsn(INVOKESPECIAL, BASE, "<init>", "(L" + DESCRIPTOR + ";Ljava/lang/String;I)V", false);

        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitLdcInsn("amount");
        ctor.visitInsn(ICONST_1);
        ctor.visitMethodInsn(INVOKEVIRTUAL, DESCRIPTOR, "else", "(Ljava/lang/String;I)I", false);
        ctor.visitFieldInsn(PUTFIELD, ITEM, "amount", "I");

        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitVarInsn(ALOAD, 1);
        ctor.visitLdcInsn("auto_convert_on_safezone");
        ctor.visitInsn(ICONST_0);
        ctor.visitMethodInsn(INVOKEVIRTUAL, DESCRIPTOR, "extends", "(Ljava/lang/String;Z)Z", false);
        ctor.visitFieldInsn(PUTFIELD, ITEM, "autoConvertOnSafezone", "Z");
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }
}
