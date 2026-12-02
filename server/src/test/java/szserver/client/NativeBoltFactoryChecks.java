package szserver.client;

import com.google.gson.JsonObject;
import szserver.inventory.CatalogDefinitions;
import szserver.util.GameResources;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.TreeSet;

/** Tests the shipped resource archive, item registry and original projectile reader as a unit. */
public final class NativeBoltFactoryChecks {
    public static void main(String[] args) throws Exception {
        Path server = Path.of(args[0]);
        Path runtime = Path.of(args[1]);
        Path fixtures = server.resolve("fixtures");
        Path resources = server.resolve("resources");
        for (String archive : List.of("configs", "boxes")) {
            GameResources.mount(resources.resolve(archive), resources.resolve(archive+".xeon"),
                    resources.resolve("overrides").resolve(archive));
        }
        if (args.length > 2)
            szserver.util.ItemResources.mountInstalled(resources.resolve("configs"), Path.of(args[2]));
        if(args.length>3) GameResources.mountInstalled(resources.resolve("boxes"),Path.of(args[3]));
        if(args.length>2)verifyInstalledItems(resources.resolve("configs"),Path.of(args[2]));
        Path definitions = fixtures.resolve("item-definitions.json");
        var rows = CatalogDefinitions.boltResources(resources.resolve("configs"));
        Set<Integer> declared = rows.entrySet().stream()
                .filter(entry -> entry.getValue().getAsJsonObject().get("type").getAsString().equals("bolt"))
                .map(entry -> Integer.parseInt(entry.getKey())).collect(Collectors.toSet());
        var gems = rows.entrySet().stream().filter(entry -> {
            var row = entry.getValue().getAsJsonObject();
            return row.has("type") && row.get("type").getAsString().equals("bolt_gem");
        }).map(entry -> Integer.parseInt(entry.getKey())).sorted().toList();
        try (var items = new GameItems(runtime,server.resolve("registries/client-current-item-states.json"))) {
            items.warmGameplay(definitions,fixtures.resolve("artifact-settings.json"));
            for(String key:szserver.util.ItemResources.definitions(resources.resolve("configs")).keySet())
                check(items.hasItemFactory(Integer.parseInt(key)),"missing native stack factory for "+key);
            var rules = items.warmBolts();
            check(rules.keySet().equals(declared), "factory IDs differ from configs.xeon");
            int variants = 0, changed = 0;
            for (int id : new TreeSet<>(rules.keySet())) {
                var stack = items.createStack(id,1,0,new JsonObject());
                byte[] appearance=items.appearance(stack);
                check(appearance.length>7 && java.nio.ByteBuffer.wrap(appearance).getInt()==id,"bolt appearance "+id);
                var base = items.boltProjectile(stack,0,0,0,0);
                check(base.actorType()==6 && modifier(base)==0 && base.velocity().z()>0, "base bolt "+id);
                var aimed = items.boltProjectile(stack,0,0,90,0);
                check(aimed.velocity().x()<0 && Math.abs(aimed.velocity().z())<.01, "native yaw "+id);
                for (int gem : gems) {
                    szserver.inventory.ItemStack socket;
                    var attachment = items.createStack(gem,1,0,new JsonObject());
                    try {
                        socket = items.bolt(stack,attachment).weapon();
                    } catch (java.io.IOException | IllegalArgumentException e) {
                        if ("bolt_modifier_incompatible".equals(e.getMessage())) continue;
                        throw e;
                    }
                    check(!java.util.Arrays.equals(items.appearance(socket),appearance),"equipped gem appearance "+id+"/"+gem);
                    var variant = items.boltProjectile(socket,0,0,0,0);
                    check(variant.actorType()==base.actorType() && modifier(variant)==gem,
                            "native modifier "+id+"/"+gem);
                    variants++;
                    if (variant.speed()!=base.speed() || variant.gravity()!=base.gravity()
                            || variant.breakOnContact()!=base.breakOnContact()) changed++;
                }
            }
            check(variants>0 && changed>0, "installed bolt catalogue lost variants");
            System.out.printf("PASS %d native bolts, %d mounted variants, %d changes to motion/contact%n",
                    rules.size(),variants,changed);
        }
    }

    private static void verifyInstalledItems(Path root,Path file)throws Exception{
        var original=new szserver.util.XeonArchive(file);
        var expected=new JsonObject();
        for(String name:original.names()){
            if(!name.startsWith("assets/")||!name.contains("/items/")||!name.endsWith(".json"))continue;
            var document=com.google.gson.JsonParser.parseString(new String(original.read(name),java.nio.charset.StandardCharsets.UTF_8));
            for(var entry:document.isJsonArray()?document.getAsJsonArray():List.of(document)){
                if(!entry.isJsonObject())continue;
                var row=entry.getAsJsonObject();
                if(row.has("item_id")&&row.has("type"))expected.add(row.get("item_id").getAsString(),row);
            }
        }
        check(expected.equals(szserver.util.ItemResources.definitions(root)),"installed XEON item declarations changed");
    }

    private static int modifier(BoltProjectile bolt) {
        byte[] tail = bolt.subtype();
        return Byte.toUnsignedInt(tail[tail.length-3])*256+Byte.toUnsignedInt(tail[tail.length-2]);
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
