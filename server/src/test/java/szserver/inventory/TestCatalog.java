package szserver.inventory;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;

public final class TestCatalog {
    private TestCatalog() {}
    public static ItemCatalog current(Path fixture) throws Exception { return read(fixture,false); }
    public static ItemCatalog previous(Path fixture) throws Exception { return read(fixture,true); }
    private static ItemCatalog read(Path fixture,boolean oldGeometry) throws Exception {
        return new ItemCatalog(JsonParser.parseString(Files.readString(fixture)).getAsJsonObject(),oldGeometry);
    }
}
