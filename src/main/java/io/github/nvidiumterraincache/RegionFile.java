package io.github.nvidiumterraincache;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Append-only payloads with two alternating, independently validated index snapshots. */
final class RegionFile implements AutoCloseable {
    private static final int MAGIC = 0x4e544332; // NTC2
    private static final int ZIP_MAGIC = 0x504b0304;
    private static final int SLOTS = 256;
    private static final int ENTRY_BYTES = Long.BYTES + 4 * Integer.BYTES;
    private static final int INDEX_BYTES = Long.BYTES + SLOTS * ENTRY_BYTES + Integer.BYTES;
    private static final int DATA_START = Integer.BYTES + 2 * INDEX_BYTES;
    private static final int MIN_COMPACT_WASTE = 1024 * 1024;
    private static final ReentrantReadWriteLock[] FILE_LOCKS = new ReentrantReadWriteLock[64];

    static {
        for (int i = 0; i < FILE_LOCKS.length; i++) FILE_LOCKS[i] = new ReentrantReadWriteLock(true);
    }

    private record Entry(long offset, int length, int rawLength, int codec, int checksum) {}
    private record Index(long generation, Entry[] entries) {}
    private record Payload(byte[] bytes, int rawLength, int codec) {}

    private static final class InvalidRegion extends IOException {
        InvalidRegion(String message) { super(message); }
    }

    private final FileChannel channel;
    private final ZipFile legacy;
    private final Index index;
    private Lock snapshotLock;

    private RegionFile(FileChannel channel, ZipFile legacy, Index index) {
        this.channel = channel;
        this.legacy = legacy;
        this.index = index;
    }

    static RegionFile open(Path file) throws IOException {
        Lock lock = fileLock(file).readLock();
        lock.lock();
        RegionFile snapshot = null;
        try {
            snapshot = openFile(file);
            if (snapshot != null) snapshot.snapshotLock = lock;
            return snapshot;
        } finally {
            if (snapshot == null) lock.unlock();
        }
    }

    private static ReentrantReadWriteLock fileLock(Path file) {
        return FILE_LOCKS[file.toAbsolutePath().normalize().hashCode() & (FILE_LOCKS.length - 1)];
    }

    private static RegionFile openFile(Path file) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            FileChannel channel;
            try {
                channel = FileChannel.open(file, StandardOpenOption.READ);
            } catch (NoSuchFileException exception) {
                return null;
            }
            boolean transferred = false;
            try {
                ByteBuffer magic = ByteBuffer.allocate(Integer.BYTES);
                if (!readFully(channel, magic, 0)) throw new InvalidRegion("Incomplete terrain region");
                int value = magic.flip().getInt();
                if (value == MAGIC) {
                    var index = loadIndex(channel);
                    transferred = true;
                    return new RegionFile(channel, null, index);
                }
                if (value != ZIP_MAGIC) throw new InvalidRegion("Unknown terrain region format");
            } finally {
                if (!transferred) channel.close();
            }
            try {
                return new RegionFile(null, new ZipFile(file.toFile()), null);
            } catch (NoSuchFileException | ZipException exception) {
                // The writer may have published an upgraded file between the two opens.
                if (attempt != 0) throw new InvalidRegion("Cannot read the legacy terrain region");
            }
        }
        throw new AssertionError("Unreachable terrain open retry");
    }

    static Mesh read(RegionFile file, int slot, int quadBytes) throws IOException {
        if (file == null) return null;
        Payload payload = file.payload(slot);
        if (payload == null) return null;
        return MeshCompression.mesh(payload.bytes, payload.rawLength, payload.codec, quadBytes);
    }

    private Payload payload(int slot) throws IOException {
        if (legacy != null) return legacyPayload(slot);
        Entry entry = index.entries[slot];
        if (entry == null) return null;
        byte[] bytes = new byte[entry.length];
        if (!readFully(channel, ByteBuffer.wrap(bytes), entry.offset)
                || checksum(bytes, bytes.length) != entry.checksum) throw new IOException("Invalid terrain section payload");
        return new Payload(bytes, entry.rawLength, entry.codec);
    }

    private Payload legacyPayload(int slot) throws IOException {
        ZipEntry entry = legacy.getEntry(Integer.toString(slot));
        if (entry == null) return null;
        if (entry.getMethod() != ZipEntry.STORED || entry.getSize() <= 0
                || entry.getSize() > MeshCompression.MAX_PACKED_BYTES) throw new IOException("Invalid legacy terrain entry");
        byte[] data;
        try (var input = legacy.getInputStream(entry)) {
            data = input.readNBytes((int) entry.getSize());
        }
        var crc = new CRC32();
        crc.update(data);
        if (data.length != entry.getSize() || crc.getValue() != entry.getCrc()) throw new IOException("Damaged legacy terrain entry");
        return new Payload(data, 0, MeshCompression.DEFLATE);
    }

    static long update(Path file, Map<Integer, Mesh> changes) throws IOException {
        int codec = CacheSettings.get().fastCompression() ? MeshCompression.LZ4 : MeshCompression.DEFLATE;
        return update(file, changes, codec);
    }

    static long update(Path file, Map<Integer, Mesh> changes, int codec) throws IOException {
        if (changes.isEmpty()) return 0;
        RegionFile previous;
        try {
            previous = openFile(file);
        } catch (InvalidRegion exception) {
            previous = null;
        }
        if (previous == null || previous.legacy != null) {
            return replace(file, previous, changes, codec);
        }
        Index index;
        try (var snapshot = previous) {
            index = snapshot.index;
        }
        int changed = 0;
        long appended = 0;
        long live = 0;
        long length;
        try (var output = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            Entry[] entries = index.entries.clone();
            long position = output.size();
            for (var change : changes.entrySet()) {
                int slot = change.getKey();
                Mesh mesh = change.getValue();
                if (mesh == null) {
                    if (entries[slot] != null) {
                        entries[slot] = null;
                        changed++;
                    }
                    continue;
                }
                Payload payload = encode(mesh, codec);
                Entry entry = makeEntry(payload, position);
                if (samePayload(output, entries[slot], entry, payload.bytes)) continue;
                writeFully(output, ByteBuffer.wrap(payload.bytes), position);
                entries[slot] = entry;
                position += payload.bytes.length;
                appended += payload.bytes.length;
                changed++;
            }
            if (changed == 0) return 0;
            publish(output, new Index(index.generation + 1, entries));
            for (Entry entry : entries) {
                if (entry != null) live += entry.length;
            }
            length = position;
        }
        long written = appended + INDEX_BYTES;
        try {
            if (live == 0) {
                delete(file);
            } else if (length - DATA_START - live >= Math.max(MIN_COMPACT_WASTE, live)) {
                written += replace(file, openFile(file), Map.of(), codec);
            }
        } catch (IOException exception) {
            // The append is already committed. An open reader or full disk can defer compaction.
        }
        return written;
    }

    private static boolean samePayload(FileChannel file, Entry previous, Entry next, byte[] payload) throws IOException {
        if (previous == null || previous.length != next.length || previous.rawLength != next.rawLength
                || previous.codec != next.codec || previous.checksum != next.checksum) return false;
        ByteBuffer bytes = ByteBuffer.allocate(previous.length);
        return readFully(file, bytes, previous.offset) && java.util.Arrays.equals(bytes.array(), payload);
    }

    private static long replace(Path file, RegionFile previous, Map<Integer, Mesh> changes, int codec) throws IOException {
        if (previous == null && changes.values().stream().allMatch(mesh -> mesh == null)) return 0;
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        long end = DATA_START;
        try {
            try (previous) {
                Files.createDirectories(file.getParent());
                try (var output = FileChannel.open(temporary, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    ByteBuffer header = ByteBuffer.allocate(DATA_START);
                    header.putInt(MAGIC).rewind();
                    writeFully(output, header, 0);
                    var entries = new Entry[SLOTS];
                    for (int slot = 0; slot < SLOTS; slot++) {
                        Payload payload;
                        if (changes.containsKey(slot)) {
                            Mesh mesh = changes.get(slot);
                            payload = mesh == null ? null : encode(mesh, codec);
                        } else {
                            if (previous == null) continue;
                            try {
                                payload = previous.payload(slot);
                            } catch (IOException exception) {
                                continue;
                            }
                        }
                        if (payload == null) continue;
                        writeFully(output, ByteBuffer.wrap(payload.bytes), end);
                        entries[slot] = makeEntry(payload, end);
                        end += payload.bytes.length;
                    }
                    if (end > DATA_START) publish(output, new Index(1, entries));
                }
            }
            if (end == DATA_START) {
                delete(file);
                return 0;
            }
            // Windows cannot replace a region while a ZIP or file snapshot still has it open.
            // Only publishing waits for readers. Encoding and append writes run concurrently.
            Lock lock = fileLock(file).writeLock();
            lock.lock();
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                lock.unlock();
            }
            return end;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    static void delete(Path file) throws IOException {
        Lock lock = fileLock(file).writeLock();
        lock.lock();
        try {
            Files.deleteIfExists(file);
        } finally {
            lock.unlock();
        }
    }

    private static Payload encode(Mesh mesh, int codec) throws IOException {
        byte[] raw = MeshCompression.serialize(mesh);
        return new Payload(MeshCompression.encode(raw, codec), raw.length, codec);
    }

    private static Entry makeEntry(Payload payload, long offset) {
        return new Entry(offset, payload.bytes.length, payload.rawLength, payload.codec,
                checksum(payload.bytes, payload.bytes.length));
    }

    private static void publish(FileChannel file, Index index) throws IOException {
        file.force(false);
        ByteBuffer buffer = ByteBuffer.allocate(INDEX_BYTES);
        buffer.putLong(index.generation);
        for (Entry entry : index.entries) {
            if (entry == null) {
                buffer.putLong(0).putInt(0).putInt(0).putInt(0).putInt(0);
            } else {
                buffer.putLong(entry.offset).putInt(entry.length).putInt(entry.rawLength)
                        .putInt(entry.codec).putInt(entry.checksum);
            }
        }
        buffer.putInt(checksum(buffer.array(), INDEX_BYTES - Integer.BYTES)).flip();
        writeFully(file, buffer, Integer.BYTES + (index.generation & 1) * INDEX_BYTES);
        file.force(true);
    }

    private static Index loadIndex(FileChannel file) throws IOException {
        Index first = readIndex(file, Integer.BYTES);
        Index second = readIndex(file, Integer.BYTES + INDEX_BYTES);
        if (first == null && second == null) throw new InvalidRegion("No committed terrain region index");
        return second == null || first != null && first.generation > second.generation ? first : second;
    }

    private static Index readIndex(FileChannel file, long position) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(INDEX_BYTES);
        if (!readFully(file, buffer, position)) return null;
        int crc = buffer.getInt(INDEX_BYTES - Integer.BYTES);
        if (crc != checksum(buffer.array(), INDEX_BYTES - Integer.BYTES)) return null;
        long generation = buffer.flip().getLong();
        if (generation <= 0) return null;
        long lengthOnDisk = file.size();
        Entry[] entries = new Entry[SLOTS];
        for (int i = 0; i < SLOTS; i++) {
            long offset = buffer.getLong();
            int length = buffer.getInt();
            int raw = buffer.getInt();
            int codec = buffer.getInt();
            int checksum = buffer.getInt();
            if (offset == 0 && length == 0) continue;
            if (length <= 0 || length > MeshCompression.MAX_PACKED_BYTES || offset < DATA_START
                    || offset > lengthOnDisk - length || raw < 0 || raw > MeshCompression.MAX_RAW_BYTES
                    || (codec != MeshCompression.DEFLATE && codec != MeshCompression.LZ4)
                    || (codec == MeshCompression.LZ4 && raw < MeshCompression.HEADER_BYTES)) return null;
            entries[i] = new Entry(offset, length, raw, codec, checksum);
        }
        return new Index(generation, entries);
    }

    private static int checksum(byte[] data, int length) {
        var crc = new CRC32C();
        crc.update(data, 0, length);
        return (int) crc.getValue();
    }

    private static boolean readFully(FileChannel channel, ByteBuffer output, long offset) throws IOException {
        while (output.hasRemaining()) {
            int length = channel.read(output, offset);
            if (length <= 0) return false;
            offset += length;
        }
        return true;
    }

    private static void writeFully(FileChannel channel, ByteBuffer data, long offset) throws IOException {
        while (data.hasRemaining()) {
            int length = channel.write(data, offset);
            if (length <= 0) throw new EOFException("Could not write terrain region");
            offset += length;
        }
    }

    @Override
    public void close() throws IOException {
        try {
            if (legacy != null) legacy.close();
            if (channel != null) channel.close();
        } finally {
            if (snapshotLock != null) {
                snapshotLock.unlock();
                snapshotLock = null;
            }
        }
    }
}
