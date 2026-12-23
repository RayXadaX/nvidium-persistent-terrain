package io.github.nvidiumterraincache;

import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

final class MeshCompression {
    static final int DEFLATE = 1;
    static final int LZ4 = 2;
    static final int HEADER_BYTES = 22;
    static final int MAX_RAW_BYTES = Mesh.MAX_BYTES + HEADER_BYTES + Integer.BYTES;
    static final int MAX_PACKED_BYTES = MAX_RAW_BYTES + 16_384;
    private static final LZ4Factory LZ4_FACTORY = LZ4Factory.fastestJavaInstance();

    private MeshCompression() {}

    static byte[] serialize(Mesh mesh) {
        var bytes = ByteBuffer.allocate(mesh.serializedSize());
        bytes.putInt(mesh.encodedBounds());
        if (mesh.translucent() != 0) bytes.putInt(mesh.translucent());
        for (int count : mesh.counts()) bytes.putShort((short) count);
        bytes.putInt(mesh.vertices().length).put(mesh.vertices());
        return bytes.array();
    }

    static byte[] encode(byte[] raw, int codec) throws IOException {
        if (codec == LZ4) return LZ4_FACTORY.fastCompressor().compress(raw);
        if (codec != DEFLATE) throw new IOException("Unknown terrain codec " + codec);
        var output = new ByteArrayOutputStream(raw.length / 2);
        var deflater = new Deflater(Deflater.BEST_SPEED);
        try (var compressed = new DeflaterOutputStream(output, deflater)) {
            compressed.write(raw);
        } finally {
            deflater.end();
        }
        return output.toByteArray();
    }

    static byte[] decode(byte[] packed, int rawLength, int codec) throws IOException {
        if (rawLength < 0 || rawLength > MAX_RAW_BYTES) throw new IOException("Invalid terrain payload size");
        if (codec == LZ4) {
            try {
                byte[] output = LZ4_FACTORY.safeDecompressor().decompress(packed, rawLength);
                if (output.length != rawLength) throw new IOException("Invalid LZ4 terrain payload size");
                return output;
            } catch (LZ4Exception exception) {
                throw new IOException("Invalid LZ4 terrain payload", exception);
            }
        }
        if (codec != DEFLATE) throw new IOException("Unknown terrain codec " + codec);
        try (var stream = new InflaterInputStream(new ByteArrayInputStream(packed))) {
            byte[] output = stream.readNBytes(rawLength + 1);
            if (output.length != rawLength || stream.read() != -1) throw new IOException("Invalid DEFLATE terrain payload size");
            return output;
        }
    }

    static Mesh mesh(byte[] packed, int rawLength, int codec, int quadBytes) throws IOException {
        var data = codec == DEFLATE ? new InflaterInputStream(new ByteArrayInputStream(packed))
                : new ByteArrayInputStream(decode(packed, rawLength, codec));
        try (var input = new DataInputStream(data)) {
            Mesh result = Mesh.read(input, quadBytes);
            if (rawLength != 0 && rawLength != result.serializedSize()) {
                throw new IOException("Invalid terrain payload size");
            }
            return result;
        }
    }
}
