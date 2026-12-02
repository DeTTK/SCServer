import java.nio.file.*;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

public final class InstallUpgradeAudio implements Opcodes {
    private static final String SCREEN = "1034210440", PLAYER = "1831969298", ANIMATION = "838872084";
    private static final String PLAY = "(L1831969298;Ljava/lang/String;FFLjava/lang/String;)I";
    private static final String FRAME = "(L838872084;ILjava/lang/Runnable;Ljava/lang/String;)V";

    private static final String SUPPORT = "sz/compat/UpgradeAudio$SupportSlot";

    private static final String SERVICE = "1445426193", MATERIAL = "sz/compat/UpgradeAudio$MaterialSlot";

    public static void main(String[] args) throws Exception {
        try (JarFile game = new JarFile(args[1])) {
            var reader = new ClassReader(game.getInputStream(game.getJarEntry(SCREEN + ".class")));
            var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int[] sites = new int[5];
            reader.accept(new ClassVisitor(ASM9, writer) {
                @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                    var next = super.visitMethod(a, n, d, s, e);
                    if (n.equals("<init>") || (n.equals("byte") && d.equals("()V"))) {
                        boolean constructor = n.equals("<init>");
                        return new MethodVisitor(ASM9, next) {
                            @Override public void visitInsn(int opcode) {
                                if (opcode == RETURN) {
                                    observeMaterial(this.mv, SCREEN, constructor);
                                    visitVarInsn(ALOAD, 0);
                                    if (constructor) {
                                        visitTypeInsn(NEW, SUPPORT);
                                        super.visitInsn(DUP);
                                        visitMethodInsn(INVOKESPECIAL, SUPPORT, "<init>", "()V", false);
                                        visitFieldInsn(PUTFIELD, SCREEN, "bscpSupportSlot", "L" + SUPPORT + ";");
                                        sites[3]++;
                                    } else {
                                        visitFieldInsn(GETFIELD, SCREEN, "bscpSupportSlot", "L" + SUPPORT + ";");
                                        visitVarInsn(ALOAD, 0);
                                        visitMethodInsn(INVOKEVIRTUAL, SCREEN, "case", "()L211097523;", false);
                                        visitMethodInsn(INVOKESTATIC, SCREEN, "bscpSupportId", "(L211097523;)I", false);
                                        visitMethodInsn(INVOKEVIRTUAL, SUPPORT, "update", "(I)V", false);
                                        sites[4]++;
                                    }
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    if (!n.equals("default") || !d.equals("(Z)V")) return next;
                    return new MethodVisitor(ASM9, next) {
                        @Override public void visitVarInsn(int op, int slot) {
                            if (op == ASTORE && slot == 2) {
                                super.visitVarInsn(ALOAD, 0);
                                super.visitMethodInsn(INVOKEVIRTUAL, SCREEN, "void", "()L211097523;", false);
                                visitInsn(SWAP); // stack, legacy
                                super.visitVarInsn(ASTORE, 2);
                                super.visitVarInsn(ILOAD, 1);
                                visitFieldInsn(GETSTATIC, SCREEN, "transient", "Z");
                                super.visitVarInsn(ALOAD, 2);
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/UpgradeAudio", "result",
                                        "(Ljava/lang/Object;ZZLjava/lang/String;)Ljava/lang/String;", false);
                                sites[0]++;
                            }
                            super.visitVarInsn(op, slot);
                        }
                        @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                            if (owner.equals(PLAYER) && name.equals("class") && desc.equals("(Ljava/lang/String;FF)I")) {
                                visitVarInsn(ALOAD, 2);
                                super.visitMethodInsn(INVOKESTATIC, SCREEN, "bscpLegacySound", PLAY, false);
                                sites[1]++;
                            } else if (owner.equals(ANIMATION) && name.equals("boolean") && desc.equals("(ILjava/lang/Runnable;)V")) {
                                visitVarInsn(ALOAD, 2);
                                super.visitMethodInsn(INVOKESTATIC, SCREEN, "bscpLegacyFrame", FRAME, false);
                                sites[2]++;
                            } else super.visitMethodInsn(op, owner, name, desc, itf);
                        }
                    };
                }
            }, 0);
            if (sites[0] != 1 || sites[1] != 2 || sites[2] != 1 || sites[3] != 1 || sites[4] != 1) throw new IllegalStateException("Upgrade audio ABI changed");
            writer.visitField(ACC_PRIVATE | ACC_FINAL, "bscpSupportSlot", "L" + SUPPORT + ";", null, null).visitEnd();
            materialField(writer);
            supportId(writer);
            patchService(game, args[0], "1996692418", "while", "repair_process");
            patchService(game, args[0], "1445426193", "assert", "restore_process");
            legacyBridge(writer, false);
            legacyBridge(writer, true);
            Files.write(Path.of(args[0], SCREEN + ".class"), writer.toByteArray());
        }
    }

    private static void materialField(ClassWriter writer) {
        writer.visitField(ACC_PRIVATE | ACC_FINAL, "bscpMaterial", "L" + MATERIAL + ";", null, null).visitEnd();
    }

    private static void observeMaterial(MethodVisitor m, String owner, boolean constructor) {
        m.visitVarInsn(ALOAD, 0);
        if (constructor) {
            m.visitTypeInsn(NEW, MATERIAL);
            m.visitInsn(DUP);
            m.visitLdcInsn(owner.equals(SERVICE) ? "restore_item_placed" : "upgrade_item_placed");
            m.visitMethodInsn(INVOKESPECIAL, MATERIAL, "<init>", "(Ljava/lang/String;)V", false);
            m.visitFieldInsn(PUTFIELD, owner, "bscpMaterial", "L" + MATERIAL + ";");
            return;
        }
        m.visitFieldInsn(GETFIELD, owner, "bscpMaterial", "L" + MATERIAL + ";");
        m.visitVarInsn(ALOAD, 0);
        if (owner.equals(SERVICE)) {
            m.visitFieldInsn(GETFIELD, SERVICE, "int", "L716656527;");
            m.visitFieldInsn(GETFIELD, "716656527", "final", "L211097523;");
        } else {
            m.visitMethodInsn(INVOKEVIRTUAL, SCREEN, "int", "()L211097523;", false);
        }
        m.visitMethodInsn(INVOKEVIRTUAL, MATERIAL, "update", "(Ljava/lang/Object;)V", false);
    }

    private static void supportId(ClassWriter writer) {
        var m = writer.visitMethod(ACC_PRIVATE | ACC_STATIC, "bscpSupportId", "(L211097523;)I", null, null);
        m.visitCode();
        Label present = new Label();
        m.visitVarInsn(ALOAD, 0);
        m.visitJumpInsn(IFNONNULL, present);
        m.visitInsn(ICONST_M1);
        m.visitInsn(IRETURN);
        m.visitLabel(present);
        m.visitFrame(F_SAME, 0, null, 0, null);
        m.visitVarInsn(ALOAD, 0);
        m.visitMethodInsn(INVOKEVIRTUAL, "211097523", "continue", "()I", false);
        m.visitInsn(IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
    }

    private static void patchService(JarFile game, String output, String screen, String action, String event) throws Exception {
        var reader = new ClassReader(game.getInputStream(game.getJarEntry(screen + ".class")));
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] replacements = new int[3];
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                var next = super.visitMethod(access, name, desc, signature, errors);
                boolean constructor = name.equals("<init>");
                if (screen.equals(SERVICE) && (constructor || (name.equals("byte") && desc.equals("()V")))) {
                    return new MethodVisitor(ASM9, next) {
                        @Override public void visitInsn(int opcode) {
                            if (opcode == RETURN) {
                                observeMaterial(mv, SERVICE, constructor);
                                replacements[constructor ? 1 : 2]++;
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                if (!name.equals(action) || !desc.equals("()V")) return next;
                return new MethodVisitor(ASM9, next) {
                    @Override public void visitInsn(int opcode) {
                        super.visitInsn(opcode);
                        if (opcode != AALOAD) return;
                        visitVarInsn(ALOAD, 0);
                        visitMethodInsn(INVOKEVIRTUAL, screen, "void", "()L211097523;", false);
                        visitLdcInsn(event);
                        visitMethodInsn(INVOKESTATIC, "sz/compat/UpgradeAudio", "service",
                                "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;", false);
                        replacements[0]++;
                    }
                };
            }
        }, 0);
        if (screen.equals(SERVICE)) {
            if (replacements[1] != 1 || replacements[2] != 1) throw new IllegalStateException("Restore slot ABI changed");
            materialField(writer);
        }
        if (replacements[0] != 1) throw new IllegalStateException("Service audio ABI changed: " + screen);
        Files.write(Path.of(output, screen + ".class"), writer.toByteArray());
    }

    private static void legacyBridge(ClassWriter writer, boolean frame) {
        var m = writer.visitMethod(ACC_PRIVATE | ACC_STATIC, frame ? "bscpLegacyFrame" : "bscpLegacySound",
                frame ? FRAME : PLAY, null, null);
        m.visitCode();
        Label play = new Label();
        m.visitVarInsn(ALOAD, frame ? 3 : 4);
        m.visitJumpInsn(IFNONNULL, play);
        if (!frame) m.visitInsn(ICONST_M1);
        m.visitInsn(frame ? RETURN : IRETURN);
        m.visitLabel(play);
        m.visitFrame(F_SAME, 0, null, 0, null);
        m.visitVarInsn(ALOAD, 0);
        m.visitVarInsn(frame ? ILOAD : ALOAD, 1);
        m.visitVarInsn(frame ? ALOAD : FLOAD, 2);
        if (!frame) m.visitVarInsn(FLOAD, 3);
        m.visitMethodInsn(INVOKEVIRTUAL, frame ? ANIMATION : PLAYER, frame ? "boolean" : "class",
                frame ? "(ILjava/lang/Runnable;)V" : "(Ljava/lang/String;FF)I", false);
        m.visitInsn(frame ? RETURN : IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
    }
}
