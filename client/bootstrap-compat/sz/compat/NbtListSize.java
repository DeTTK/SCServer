package sz.compat;

public final class NbtListSize {
    private NbtListSize() {}

    public static int initialCapacity(int length, byte elementType) {
        if (elementType == 0 && length > 0) {
            throw new IllegalArgumentException("Invalid tag type of a non-empty list");
        }
        if (length < 0 || length > 16_777_216) {
            throw new IllegalArgumentException("Invalid NBT list length: " + length);
        }
        return Math.min(length, 256);
    }
}
