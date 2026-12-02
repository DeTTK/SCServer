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
            installHierarchyPaste(game, Path.of(args[0]));
            installMeshPaste(game, Path.of(args[0]));
            installModeller(game, Path.of(args[0]));
            Files.write(Path.of(args[0], editor + ".class"), writer.toByteArray());
        }
    }

    private static void installHierarchyPaste(JarFile game, Path output) throws Exception {
        String mode = "775872119";
        var reader = new ClassReader(game.getInputStream(game.getJarEntry(mode + ".class")));
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] hooks = {0};
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                var out = super.visitMethod(access, name, desc, signature, errors);
                if (!name.equals("char") || !desc.equals("()V")) return out;
                return new MethodVisitor(ASM9, out) {
                    @Override public void visitMethodInsn(int op, String owner, String method, String descriptor, boolean itf) {
                        super.visitMethodInsn(op, owner, method, descriptor, itf);
                        if (op == INVOKEVIRTUAL && owner.equals("41939272") && method.equals("float") && descriptor.equals("()V")) {
                            // The clone context now knows every UUID, including parents copied after their children.
                            visitVarInsn(ALOAD, 2);
                            visitVarInsn(ALOAD, 1);
                            visitFieldInsn(GETFIELD, "41939272", "implements", "Ljava/util/HashMap;");
                            super.visitMethodInsn(INVOKESTATIC, "sz/compat/SceneLibrary", "remapParents",
                                    "(Ljava/lang/Object;Ljava/util/Map;)V", false);
                            hooks[0]++;
                        }
                    }
                };
            }
        }, 0);
        if (hooks[0] != 1) throw new IllegalStateException("Scene clipboard finalization ABI changed");
        Files.write(output.resolve(mode + ".class"), writer.toByteArray());
    }

    private static void installMeshPaste(JarFile game, Path output) throws Exception {
        String entry = "1064725133";
        var reader = new ClassReader(game.getInputStream(game.getJarEntry(entry + ".class")));
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] hooks = {0};
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                var out = super.visitMethod(access, name, desc, signature, errors);
                if (!name.equals("byte") || !desc.equals("(L1064725133;L41939272;)L1064725133;")) return out;
                return new MethodVisitor(ASM9, out) {
                    @Override public void visitInsn(int opcode) {
                        if (opcode == ARETURN) {
                            // Creation sends placement only. Request the native FULL_SAVE follow-up for mesh clones.
                            visitInsn(DUP);
                            visitInsn(DUP);
                            visitFieldInsn(GETFIELD, entry, "boolean", "L1886271463;");
                            visitMethodInsn(INVOKEVIRTUAL, "1886271463", "private", "()L1079929180;", false);
                            visitTypeInsn(INSTANCEOF, "969152474");
                            visitVarInsn(ALOAD, 2);
                            visitFieldInsn(GETFIELD, entry, "enum", "Z");
                            visitInsn(IOR);
                            visitFieldInsn(PUTFIELD, entry, "enum", "Z");
                            hooks[0]++;
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        if (hooks[0] != 1) throw new IllegalStateException("Scene clipboard clone ABI changed");
        Files.write(output.resolve(entry + ".class"), writer.toByteArray());
    }

    private static void installModeller(JarFile game, Path output) throws Exception {
        String panel = "1441293308";
        var reader = new ClassReader(game.getInputStream(game.getJarEntry(panel + ".class")));
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        int[] hooks = {0, 0};
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                var out = super.visitMethod(access, name, desc, signature, errors);
                if (name.equals("abstract") || name.equals("super") || name.equals("do")) {
                    return new MethodVisitor(ASM9, out) {
                        @Override public void visitMethodInsn(int op, String owner, String method, String descriptor, boolean itf) {
                            if (op == INVOKESTATIC && owner.equals("java/lang/String") && method.equals("format")
                                    && descriptor.equals("(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;")) {
                                super.visitMethodInsn(INVOKESTATIC, "sz/compat/SceneLibrary", "formatObj", descriptor, false);
                                hooks[1]++;
                            } else super.visitMethodInsn(op, owner, method, descriptor, itf);
                        }
                    };
                }
                if (!name.equals("public") || !desc.equals("(L980961458;Z)V")) return out;
                return new MethodVisitor(ASM9, out) {
                    @Override public void visitFieldInsn(int opcode, String owner, String name, String desc) {
                        if (opcode == GETFIELD && owner.equals(panel) && name.equals("break") && desc.equals("Ljava/lang/String;")) {
                            visitVarInsn(ALOAD, 1);
                            visitMethodInsn(INVOKESTATIC, "sz/compat/SceneLibrary", "modeller", "(Ljava/lang/Object;)V", false);
                            hooks[0]++;
                        }
                        super.visitFieldInsn(opcode, owner, name, desc);
                    }
                };
            }
        }, 0);
        if (hooks[0] != 1 || hooks[1] != 5) throw new IllegalStateException("Modeller file panel ABI changed");
        Files.write(output.resolve(panel + ".class"), writer.toByteArray());
    }
}
