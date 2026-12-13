package sz.compat;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Temporary snapshot shared by the render-thread capture and the GLB writer. */
final class MapExportSpool implements AutoCloseable {
    record Slice(long offset, int size) {}

    private final Path path;
    private final FileChannel channel;
    private long size;

    static MapExportSpool create(Path target) throws IOException {
        Path directory = target.toAbsolutePath().getParent();
        Files.createDirectories(directory);
        Path path = Files.createTempFile(directory, ".map-capture-", ".bin");
        try {
            return new MapExportSpool(path, FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE));
        } catch (IOException failure) {
            try { Files.deleteIfExists(path); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private MapExportSpool(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    long size() { return size; }

    Slice append(ByteBuffer data) throws IOException {
        Slice slice = new Slice(size, data.remaining());
        while (data.hasRemaining()) size += channel.write(data, size);
        return slice;
    }

    ByteBuffer read(Slice slice) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(slice.size).order(ByteOrder.LITTLE_ENDIAN);
        while (data.hasRemaining()) {
            if (channel.read(data, slice.offset + data.position()) < 0) throw new EOFException("Неполный снимок карты");
        }
        return data.flip();
    }

    @Override public void close() throws IOException {
        try {
            channel.close();
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
