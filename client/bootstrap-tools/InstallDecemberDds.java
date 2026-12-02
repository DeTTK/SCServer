import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallDecemberDds implements Opcodes {
    private static final String HEADER = "1277346351", FORMAT = "701021433";
    private static final String EXT = "sz/compat/DdsHeader", META = "L" + EXT + ";";
    private static final String FORMAT_METHOD = "()L" + FORMAT + ";";

    public static void main(String[] args) throws Exception {
        try (JarFile game = new JarFile(args[1])) {
            for (String owner : new String[]{HEADER, "347905427", "915639831"}) {
                var reader = new ClassReader(game.getInputStream(game.getJarEntry(owner + ".class")));
                var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
                int[] changes = {0};
                reader.accept(new ClassVisitor(ASM9, writer) {
                    @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] errors) {
                        if (owner.equals(HEADER) && name.equals("short") && desc.equals(FORMAT_METHOD)) {
                            changes[0]++;
                            return super.visitMethod(access, "bscpLegacyFormat", desc, sig, errors);
                        }
                        var next = super.visitMethod(access, name, desc, sig, errors);
                        if (owner.equals(HEADER) && name.equals("<init>"))
                            return new MethodVisitor(ASM9, next) {
                                @Override public void visitMethodInsn(int op, String host, String method, String d, boolean itf) {
                                    if (host.equals(HEADER) && method.equals("short") && d.equals(FORMAT_METHOD)) {
                                        visitVarInsn(ALOAD, 0);
                                        visitVarInsn(ALOAD, 0);
                                        visitFieldInsn(GETFIELD, HEADER, "switch", "Ljava/lang/String;");
                                        visitVarInsn(ALOAD, 1);
                                        super.visitMethodInsn(INVOKESTATIC, EXT, "read", "(Ljava/lang/String;Ljava/io/DataInput;)" + META, false);
                                        visitFieldInsn(PUTFIELD, HEADER, "bscpExtension", META);
                                        changes[0]++;
                                    }
                                    super.visitMethodInsn(op, host, method, d, itf);
                                }
                                @Override public void visitInsn(int op) {
                                    if (op == RETURN) {
                                        visitVarInsn(ALOAD, 0);
                                        super.visitInsn(DUP);
                                        visitFieldInsn(GETFIELD, HEADER, "new", "I");
                                        visitVarInsn(ALOAD, 0);
                                        visitFieldInsn(GETFIELD, HEADER, "bscpExtension", META);
                                        super.visitMethodInsn(INVOKESTATIC, EXT, "capsAfterValidation", "(I" + META + ")I", false);
                                        visitFieldInsn(PUTFIELD, HEADER, "new", "I");
                                        changes[0]++;
                                    }
                                    super.visitInsn(op);
                                }
                            };
                        boolean slices = owner.equals("347905427") && name.equals("goto") && desc.equals("(Ljava/nio/ByteBuffer;II)[L912862987;");
                        boolean upload = owner.equals("915639831") && name.equals("catch") && desc.equals("(Ljava/nio/ByteBuffer;I)V");
                        if (!slices && !upload) return next;
                        return new MethodVisitor(ASM9, next) {
                            @Override public void visitIntInsn(int op, int operand) {
                                if (op == SIPUSH && operand == 128) {
                                    visitVarInsn(ALOAD, 1);
                                    visitMethodInsn(INVOKESTATIC, EXT, "payloadOffset", "(Ljava/nio/ByteBuffer;)I", false);
                                    changes[0]++;
                                } else super.visitIntInsn(op, operand);
                            }
                        };
                    }
                    @Override public void visitEnd() {
                        if (owner.equals(HEADER)) {
                            visitField(ACC_PRIVATE, "bscpExtension", META, null, null).visitEnd();
                            var m = super.visitMethod(ACC_PUBLIC, "short", FORMAT_METHOD, null, null);
                            m.visitCode();
                            m.visitVarInsn(ALOAD, 0);
                            m.visitFieldInsn(GETFIELD, HEADER, "bscpExtension", META);
                            Label legacy = new Label();
                            m.visitJumpInsn(IFNULL, legacy);
                            m.visitVarInsn(ALOAD, 0);
                            m.visitFieldInsn(GETFIELD, HEADER, "bscpExtension", META);
                            m.visitMethodInsn(INVOKEVIRTUAL, EXT, "format", "()Ljava/lang/String;", false);
                            m.visitMethodInsn(INVOKESTATIC, FORMAT, "valueOf", "(Ljava/lang/String;)L" + FORMAT + ";", false);
                            m.visitInsn(ARETURN);
                            m.visitLabel(legacy);
                            m.visitFrame(F_SAME, 0, null, 0, null);
                            m.visitVarInsn(ALOAD, 0);
                            m.visitMethodInsn(INVOKEVIRTUAL, HEADER, "bscpLegacyFormat", FORMAT_METHOD, false);
                            m.visitInsn(ARETURN);
                            m.visitMaxs(0, 0);
                            m.visitEnd();
                        }
                        super.visitEnd();
                    }
                }, 0);
                if (changes[0] != (owner.equals(HEADER) ? 3 : 1)) throw new IllegalStateException("DDS ABI changed: " + owner);
                Files.write(Path.of(args[0], owner + ".class"), writer.toByteArray());
            }
        }
    }
}
