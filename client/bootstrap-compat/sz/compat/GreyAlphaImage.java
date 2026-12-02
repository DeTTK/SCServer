package sz.compat;

import java.nio.ByteBuffer;

public final class GreyAlphaImage {
    private GreyAlphaImage() {}

    public static void writeRow(ByteBuffer output, byte[] scanline, Enum<?> format, int bitDepth) {
        if (format.name().equals("LUMINANCE_ALPHA")) {
            output.put(scanline, 1, scanline.length - 1);
            return;
        }
        if (bitDepth != 8) throw new UnsupportedOperationException("Unsupported grey-alpha bit depth " + bitDepth);
        String channels = format.name();
        for (int i = 1; i < scanline.length; i += 2) {
            byte grey = scanline[i], alpha = scanline[i + 1];
            switch (channels) {
                case "RGBA", "BGRA" -> output.put(grey).put(grey).put(grey).put(alpha);
                case "RGB" -> output.put(grey).put(grey).put(grey);
                case "ALPHA" -> output.put(alpha);
                case "LUMINANCE" -> output.put(grey);
                default -> throw new UnsupportedOperationException("Unsupported grey-alpha destination " + channels);
            }
        }
    }
}
