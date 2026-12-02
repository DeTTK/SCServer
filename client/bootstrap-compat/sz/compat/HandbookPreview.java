package sz.compat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

public final class HandbookPreview {
    private HandbookPreview() {}

    public static JsonArray images(JsonObject article, String key) {
        JsonArray images = article.getAsJsonArray(key);
        JsonObject preview = article.getAsJsonObject("previewModel");
        if (preview == null || preview.has("item") || !preview.has("image")) return images;
        JsonArray result = new JsonArray();
        result.add(preview.getAsJsonObject("image"));
        if (images != null) for (var image : images) result.add(image);
        return result;
    }

    public static JsonObject model(JsonObject article, String key) {
        JsonObject preview = article.getAsJsonObject(key);
        if (preview != null && (preview.has("item") || preview.has("image"))) return null;
        return preview;
    }

    public static Integer item(JsonObject article) {
        JsonObject preview = article.getAsJsonObject("previewModel");
        if (preview == null || !preview.has("item")) return null;
        try {
            return Integer.valueOf(preview.get("item").getAsString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
