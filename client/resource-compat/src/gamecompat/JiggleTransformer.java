package gamecompat;

import java.lang.instrument.ClassFileTransformer;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.HexFormat;
import java.util.Map;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

/** Attach secondary motion to the promoted armor pose, after native animation. */
final class JiggleTransformer implements ClassFileTransformer, Opcodes {
    private static final String HOOK = "gamecompat/ArmorJiggle";
    private static final Map<String,String> BASES = Map.of(
        "1619781176", "ba28cf13bc61590131076b679f2646b2c26e7f56bc6e69700726fc22cc01b29c",
        "387875964", "d8b4dae47591101e240843216350a411a241af86664e2a6c9ec89a8f01f6306d",
        "1422486348", "47d7c76d8460307ab40ad1a7256178cb3e74699ebd8186338bcbb2c40b5ad908");

    @Override public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (name == null || !BASES.containsKey(name)) return null;
        try (var input = loader.getResourceAsStream(name + ".class")) {
            var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input == null ? bytes : input.readAllBytes()));
            if (!BASES.get(name).equals(hash)) throw new IllegalStateException("unknown animation ABI " + name);
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            int edits = 0;
            for (var method : node.methods) {
                for (var insn : method.instructions.toArray()) {
                    var hook = new InsnList();
                    if (name.equals("1422486348") && method.name.equals("<init>")
                            && method.desc.equals("(Ljava/lang/String;Lcom/google/gson/JsonObject;ILjava/lang/String;Ljava/lang/Integer;Ljava/lang/String;)V")
                            && insn.getOpcode() == RETURN) {
                        hook.add(new VarInsnNode(ALOAD, 2));
                        hook.add(call("registerArmor", "(Lcom/google/gson/JsonObject;)V"));
                    } else if (name.equals("1619781176") && method.name.equals("catch")
                            && method.desc.equals("(L387875964;)L1391506621;") && insn.getOpcode() == ARETURN) {
                        hook.add(new InsnNode(DUP));
                        hook.add(new VarInsnNode(ALOAD, 0));
                        hook.add(call("bind", "(Ljava/lang/Object;Ljava/lang/Object;)V"));
                    } else if (name.equals("387875964") && method.name.equals("return") && method.desc.equals("(L1118769848;)L1118769848;")
                            && insn instanceof MethodInsnNode invoke && invoke.owner.equals("1391506621") && invoke.name.equals("throw")
                            && invoke.desc.equals("(L387875964;L367932867;L1118769848;)V")) {
                        hook.add(new VarInsnNode(ALOAD, 5));
                        hook.add(new VarInsnNode(ALOAD, 0));
                        hook.add(new VarInsnNode(ALOAD, 1));
                        hook.add(call("apply", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"));
                        method.instructions.insert(insn, hook);
                        edits++;
                        continue;
                    }
                    if (hook.size() != 0) {
                        method.instructions.insertBefore(insn, hook);
                        edits++;
                    }
                }
            }
            if (edits == 0) throw new IllegalStateException("animation hook missing " + name);
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            node.accept(writer);
            return writer.toByteArray();
        } catch (Exception error) {
            System.err.println("[Armor jiggle] Cannot attach hooks: " + error);
            return null;
        }
    }

    private static MethodInsnNode call(String name, String descriptor) {
        return new MethodInsnNode(INVOKESTATIC, HOOK, name, descriptor, false);
    }
}
