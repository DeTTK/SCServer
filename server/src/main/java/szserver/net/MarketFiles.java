package szserver.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import java.util.function.Consumer;

/** Read the pre-release files once. Never write these files or replace a damaged save with defaults. */
final class MarketFiles {
    private MarketFiles() {}

    static void importLegacy(Path file, Consumer<JsonObject> load) {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("not a regular file");
            load.accept(JsonParser.parseString(Files.readString(file)).getAsJsonObject());
        } catch (IOException | RuntimeException bad) {
            Path backup = file.resolveSibling(file.getFileName() + ".broken-" + UUID.randomUUID());
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.copy(file, backup); }
                catch (IOException copyFailure) { bad.addSuppressed(copyFailure); }
            }
            throw new IllegalStateException("market_import_failed: " + file + " (original preserved)", bad);
        }
    }
}
