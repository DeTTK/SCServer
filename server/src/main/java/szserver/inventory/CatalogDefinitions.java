package szserver.inventory;

import com.google.gson.*;
import java.io.IOException;
import java.nio.file.*;
import szserver.util.GameResources;
import szserver.util.ItemResources;

/** Declared resources plus separately proven native builtins; never replace a resource row. */
public final class CatalogDefinitions {
    private CatalogDefinitions(){}
    public static JsonObject read(Path file)throws Exception {
        JsonObject live=ItemResources.definitions(ItemResources.root(file));
        JsonObject rows=new JsonObject();
        for(var entry:live.entrySet()){
            var row=entry.getValue().getAsJsonObject();
            rows.add(entry.getKey(),ItemResources.hasDynamicRegistration(row)?row:ItemResources.resolved(row,live));
        }
        ItemResources.addIntrinsic(ItemResources.root(file),rows);
        return rows;
    }
    public static boolean isBolt(JsonObject row) {
        return row.has("type") && (row.get("type").getAsString().equals("bolt")
                || row.get("type").getAsString().equals("bolt_gem"));
    }

    public static JsonObject boltResources(Path configs) throws IOException {
        JsonObject definitions = ItemResources.definitions(configs);
        definitions.entrySet().removeIf(entry -> !isBolt(entry.getValue().getAsJsonObject()));
        return definitions;
    }
}
