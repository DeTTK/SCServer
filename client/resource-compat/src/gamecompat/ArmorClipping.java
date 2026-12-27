package gamecompat;

/**
 * Hidden body parts under armour. Game data of 2026-12-26 selects them by vertex colour (uniform apc_clippedParts, attribute
 * colorIn). This client selects them by bone and sets the uniform clp_mask, and it declares colorIn only for models that have
 * vertex colours, so the new text does not compile and the armour is drawn black or not at all.
 */
public final class ArmorClipping {
    private static final String UNIFORM = "uniform ivec4 clp_mask;\n";
    private static final String EXIT = """
            int clp_bone = int(animationData.x);
            bool clp_hidden = clp_bone >= 0 && clp_bone < 128 && ((clp_mask[clp_bone / 32] >> (clp_bone % 32)) & 1) != 0;
            gl_ClipDistance[0] = clp_hidden ? -1.0 : 1.0;
            """;
    private ArmorClipping() {}

    /** Shader text as this client can use it; anything but the two vertex colour texts is returned unchanged. */
    public static String source(String text) {
        if (text == null || !text.contains("apc_clippedParts")) return text;
        return text.contains("gl_ClipDistance") ? EXIT : UNIFORM;
    }
}
