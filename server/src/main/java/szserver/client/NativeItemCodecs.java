package szserver.client;

import com.google.gson.JsonObject;
import org.objectweb.asm.*;
import szserver.inventory.ItemCatalog;
import szserver.util.ItemResources;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.*;

/** Resolves each wire state from the active item descriptor and its promoted factory. */
final class NativeItemCodecs {
    private static final String BASE = "1366800141", STATE = "154675812";
    private final Path runtime;
    private final ClassLoader loader;
    private final NativeFactoryRegistrations registrations;
    private final Map<String,String> states = new HashMap<>();

    NativeItemCodecs(Path runtime, ClassLoader loader) throws Exception {
        this.runtime = runtime;
        this.loader = loader;
        registrations = new NativeFactoryRegistrations(runtime, loader);
    }

    JsonObject resolve(Path catalogPath) throws Exception {
        JsonObject declarations = ItemResources.definitions(ItemResources.root(catalogPath));
        ItemCatalog catalog = new ItemCatalog(catalogPath);
        Object[] builtins = (Object[]) loader.loadClass(BASE).getField("import").get(null);
        JsonObject result = new JsonObject();
        Method defaultState = NativeMethods.instance(loader.loadClass(BASE), "default", loader.loadClass(STATE));
        for (int id = 1; id < builtins.length; id++) {
            Object builtin = builtins[id];
            JsonObject row = declarations.getAsJsonObject(Integer.toString(id));
            if (builtin == null && row == null) continue;
            JsonObject metadata = new JsonObject();
            String factory, state;
            if (builtin != null) {
                factory = builtin.getClass().getName();
                Object value = defaultState.invoke(builtin);
                state = value == null ? "" : value.getClass().getName();
            } else {
                String type = row.get("type").getAsString();
                factory = registrations.product(type);
                // These modules register via block, scene and custom handlers outside the Function registrar.
                factory = switch (type) {
                    case "climb" -> "sz.animation.fp.N519728006";
                    case "parkour" -> "sz.animation.fp.N1989102367";
                    case "game_object" -> "721517361";
                    case "block", "contamination", "contamination_leaves", "contamination_water",
                         "landmine", "simple_render" -> "973018104";
                    case "restore_component" -> "1350959442";
                    case "custom_renderer" -> "543010125";
                    case "backpack_motif" -> "946927356";
                    case "ravent/multiset_artefact" -> "702433834";
                    case bscp.items.TreeScoreTokenFactory.TYPE -> bscp.items.TreeScoreTokenFactory.NAME;
                    default -> factory;
                };
                if (szserver.inventory.NativeStackRules.singletonBuiltin(id,type)) factory = "1617869543";
                if (factory == null) throw new IOException("unregistered_item_factory:"+id+":"+type);
                state = state(factory, catalog.get(id).stackLimit());
            }
            metadata.addProperty("definition", factory);
            if (!state.isEmpty()) metadata.addProperty("state", state);
            result.add(Integer.toString(id), metadata);
        }
        return result;
    }

    private String state(String factory, int stackLimit) throws Exception {
        String kind = states.get(factory);
        if (kind == null) {
            Class<?> stateClass = loader.loadClass(STATE);
            Class<?> owner = NativeMethods.instance(loader.loadClass(factory), "default", stateClass).getDeclaringClass();
            if (owner.getName().equals(BASE)) kind = BASE;
            else {
                Set<String> created = new HashSet<>();
                Path path = runtime.resolve("classes").resolve(owner.getName().replace('.', '/')+".class");
                new ClassReader(RuntimeFiles.read(path)).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override public MethodVisitor visitMethod(int access,String name,String descriptor,String signature,String[] exceptions) {
                        if (!name.equals("default") || !descriptor.equals("()L"+STATE+";")) return null;
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override public void visitTypeInsn(int opcode,String type) {
                                if (opcode == Opcodes.NEW) created.add(type.replace('/', '.'));
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                Set<String> products = new HashSet<>();
                for (String candidate : created)
                    if (stateClass.isAssignableFrom(loader.loadClass(candidate))) products.add(candidate);
                if (products.size()!=1) throw new IOException("unresolved_native_item_state:"+factory+":"+owner.getName()+":"+products);
                kind = products.iterator().next();
            }
            states.put(factory,kind);
        }
        return kind.equals(BASE) ? (stackLimit == 1 ? STATE : "") : kind;
    }
}
