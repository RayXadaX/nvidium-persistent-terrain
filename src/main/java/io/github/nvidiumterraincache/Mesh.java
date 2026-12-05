package io.github.nvidiumterraincache;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Opaque and cutout mesh in the vertex layout used by the pinned Nvidium build. */
public record Mesh(int bounds, int[] counts, byte[] vertices) {
    public static final int MAX_BYTES = 2 * 1024 * 1024;

    public int quads() {
        int total = 0;
        for (int count : counts) total += count;
        return total;
    }

    void write(DataOutputStream out) throws IOException {
        out.writeInt(bounds);
        for (int count : counts) out.writeShort(count);
        out.writeInt(vertices.length);
        out.write(vertices);
    }

    static Mesh read(DataInputStream in, int quadBytes) throws IOException {
        int bounds = in.readInt();
        int[] counts = new int[7];
        int quads = 0;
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
        return new Mesh(bounds, counts, vertices);
    }
}
