package sz.compat;

import java.io.DataInput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public record DdsHeader(String format, boolean cube) {
    public static DdsHeader read(String fourCC, DataInput input) throws IOException {
        if ("BC4S".equals(fourCC)) return new DdsHeader("DXN_X_SIGNED", false);
        if ("BC5S".equals(fourCC)) return new DdsHeader("DXN_XY_SIGNED", false);
        if (!"DX10".equals(fourCC)) return null;
        byte[] extension = new byte[20];
        input.readFully(extension);
        ByteBuffer fields = ByteBuffer.wrap(extension).order(ByteOrder.LITTLE_ENDIAN);
        int dxgi = fields.getInt(), dimension = fields.getInt(), flags = fields.getInt(), count = fields.getInt();
        if (dimension != 3 || count != 1)
            throw new IOException("Unsupported DDS dimension " + dimension + " or array size " + count);
        String format = switch (dxgi) {
            case 2 -> "RGBA32F";
            case 10 -> "RGBA16F";
            case 16 -> "RG32F";
            case 28, 29 -> "RGBA8";
            case 34 -> "RG16F";
            case 41 -> "R32F";
            case 49 -> "RG8";
            case 50 -> "RG8UI";
            case 54 -> "R16F";
            case 71, 72 -> "DXT1";
            case 74, 75 -> "DXT3";
            case 77, 78 -> "DXT5";
            case 80 -> "DXN_X";
            case 81 -> "DXN_X_SIGNED";
            case 83 -> "DXN_XY";
            case 84 -> "DXN_XY_SIGNED";
            case 87, 91 -> "BGRA8";
            case 95 -> "BC6H_UF16";
            case 96 -> "BC6H_SF16";
            case 98, 99 -> "BC7";
            default -> throw new IOException("Unsupported DDS DXGI format " + dxgi);
        };
        return new DdsHeader(format, (flags & 4) != 0);
    }

    public static int payloadOffset(ByteBuffer file) {
        return (file.get(80) & 4) != 0 && file.get(84) == 'D' && file.get(85) == 'X'
            && file.get(86) == '1' && file.get(87) == '0' ? 148 : 128;
    }

    public static int capsAfterValidation(int legacy, DdsHeader extension) {
        return extension != null && extension.cube ? legacy | 0xfe00 : legacy;
    }
}
