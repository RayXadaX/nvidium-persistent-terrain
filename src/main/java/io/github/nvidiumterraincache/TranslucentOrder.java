package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Sort on the read worker, leaving shared RAM/disk data and solid ranges intact. */
final class TranslucentOrder {
    static Mesh prepare(Mesh mesh, int stride, long section, CacheStorage.Area area) {
        return sort(mesh, stride, section, area.x() * 16 + 8, area.y() * 16 + 8, area.z() * 16 + 8);
    }

    static Mesh sort(Mesh mesh, int stride, long section, double cameraX, double cameraY, double cameraZ) {
        int count = mesh.translucent();
        if (count < 2 || (stride != 64 && stride != 80)) return mesh;
        float x = (float) (SectionPos.x(section) * 16 - cameraX);
        float y = (float) (SectionPos.y(section) * 16 - cameraY);
        float z = (float) (SectionPos.z(section) * 16 - cameraZ);
        var buffer = ByteBuffer.wrap(mesh.vertices()).order(ByteOrder.LITTLE_ENDIAN);
        long[] order = new long[count];
        for (int i = 0; i < count; i++) {
            float cx = 0, cy = 0, cz = 0;
            for (int j = 0; j < 4; j++) {
                int offset = i * stride + j * (stride / 4);
                if (stride == 64) {
                    cx += Short.toUnsignedInt(buffer.getShort(offset)) / 2048f - 8;
                    cy += Short.toUnsignedInt(buffer.getShort(offset + 2)) / 2048f - 8;
                    cz += Short.toUnsignedInt(buffer.getShort(offset + 4)) / 2048f - 8;
                } else {
                    int high = buffer.getInt(offset), low = buffer.getInt(offset + 4);
                    cx += sodium(high, low);
                    cy += sodium(high >>> 10, low >>> 10);
                    cz += sodium(high >>> 20, low >>> 20);
                }
            }
            float dx = x + cx * .25f, dy = y + cy * .25f, dz = z + cz * .25f;
            int distance = Float.floatToIntBits(dx * dx + dy * dy + dz * dz);
            order[i] = ((long) -distance << 32) | i;
        }
        Arrays.sort(order);
        byte[] sorted = null;
        for (int i = 0; i < count; i++) {
            int source = (int) order[i];
            if (source == i) continue;
            if (sorted == null) sorted = mesh.vertices().clone();
            System.arraycopy(mesh.vertices(), source * stride, sorted, i * stride, stride);
        }
        return sorted == null ? mesh : new Mesh(mesh.bounds(), mesh.counts(), sorted, count);
    }

    private static float sodium(int high, int low) {
        int packed = ((high & 1023) << 10) | (low & 1023);
        return packed * (32f / 1048575f) - 8;
    }
}
