package io.github.nvidiumterraincache;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Nvidium stores translucent quads first, then seven solid/cutout ranges. */
public record Mesh(int bounds, int[] counts, byte[] vertices, int translucent) {
    // The high byte of the packed section bounds was reserved in legacy records.
    private static final int WITH_TRANSLUCENCY = 1 << 24;

    public Mesh(int bounds, int[] counts, byte[] vertices) {
        this(bounds, counts, vertices, 0);
    }

    int encodedBounds() {
        return translucent == 0 ? bounds : bounds | WITH_TRANSLUCENCY;
    }

    int serializedSize() {
        return vertices.length + MeshCompression.HEADER_BYTES + (translucent == 0 ? 0 : Integer.BYTES);
    }

    public static final int MAX_BYTES = 2 * 1024 * 1024;

    public int quads() {
        int total = translucent;
        for (int count : counts) total += count;
        return total;
    }

    void write(DataOutputStream out) throws IOException {
        out.writeInt(encodedBounds());
        if (translucent != 0) out.writeInt(translucent);
        for (int count : counts) out.writeShort(count);
        out.writeInt(vertices.length);
        out.write(vertices);
    }

    static Mesh read(DataInputStream in, int quadBytes) throws IOException {
        int bounds = in.readInt();
        int[] counts = new int[7];
        int translucent = 0;
        if ((bounds & WITH_TRANSLUCENCY) != 0) {
            bounds &= ~WITH_TRANSLUCENCY;
            translucent = in.readInt();
            if (translucent <= 0 || translucent > MAX_BYTES) throw new IOException("Invalid translucent count");
        }
        int quads = translucent;
        for (int i = 0; i < counts.length; i++) {
            counts[i] = in.readUnsignedShort();
            quads += counts[i];
        }
        int length = in.readInt();
        if ((bounds & 0xff000000) != 0 || length <= 0 || length > MAX_BYTES
                || length != (long) quads * quadBytes) {
            throw new IOException("Invalid terrain mesh");
        }
        byte[] vertices = new byte[length];
        in.readFully(vertices);
        if (in.read() != -1) throw new IOException("Unexpected mesh payload");
        return new Mesh(bounds, counts, vertices, translucent);
    }
}
