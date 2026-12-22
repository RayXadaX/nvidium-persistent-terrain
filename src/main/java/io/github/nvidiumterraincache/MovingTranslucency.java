package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

/** One worker reorders copies of cached transparent prefixes. Only the render thread touches GPU memory. */
final class MovingTranslucency {
    private static final int MAX_UPLOAD = 128 * 1024;
    private static final int MAX_ENTRIES = 2048;
    private static final java.util.concurrent.ExecutorService SORTER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "terrain-cache-transparency");
        thread.setDaemon(true);
        return thread;
    });
    private record Point(double x, double y, double z) {
        double distance(long key) {
            double dx = SectionPos.x(key) * 16 + 8 - x;
            double dy = SectionPos.y(key) * 16 + 8 - y;
            double dz = SectionPos.z(key) * 16 + 8 - z;
            return dx * dx + dy * dy + dz * dz;
        }
    }
    private record Entry(long key, Mesh mesh) {}
    private record Change(Entry original, Mesh sorted) {}
    private final HashMap<Long, Entry> tracked = new HashMap<>();
    private final ArrayDeque<Change> pending = new ArrayDeque<>();
    private CompletableFuture<List<Change>> worker;
    private int bytes;
    private long next;
    private Point last;
    private boolean added;

    static int reserve() {
        return Math.min(8 << 20, CacheSettings.get().ramMiB() << 16);
    }

    void remove(long key) {
        var entry = tracked.remove(key);
        if (entry != null) bytes -= entry.mesh.vertices().length;
    }

    void track(long key, Mesh mesh, int stride) {
        int length = mesh.translucent() * stride;
        if (mesh.translucent() < 2 || length > MAX_UPLOAD || bytes + length > reserve()
                || tracked.size() >= MAX_ENTRIES) return;
        var prefix = new Mesh(0, new int[7], Arrays.copyOf(mesh.vertices(), length), mesh.translucent());
        remove(key);
        tracked.put(key, new Entry(key, prefix));
        bytes += length;
        added = true;
    }

    int update(TerrainAccess terrain, double x, double y, double z, long now, int budget) {
        if (worker != null && worker.isDone()) {
            pending.addAll(worker.join());
            worker = null;
        }
        int sent = 0;
        for (int i = 0; i < 12 && !pending.isEmpty(); i++) {
            Change change = pending.peek();
            long key = change.original.key;
            if (tracked.get(key) != change.original) {
                pending.remove();
                continue;
            }
            byte[] prefix = change.sorted.vertices();
            if (sent + prefix.length > Math.min(budget, MAX_UPLOAD)) break;
            pending.remove();
            if (terrain.ntc$updateTranslucent(key, prefix)) {
                tracked.put(key, new Entry(key, change.sorted));
                sent += prefix.length;
            } else remove(key);
        }
        if (worker != null || !pending.isEmpty() || tracked.isEmpty() || now < next) return sent;
        next = now + 200_000_000L;
        if (!added && last != null && Math.abs(x - last.x) < 4 && Math.abs(y - last.y) < 4
                && Math.abs(z - last.z) < 4) return sent;
        Point camera = new Point(x, y, z);
        final Point previous = last;
        boolean includeNew = added;
        added = false;
        last = camera;
        var snapshot = new ArrayList<>(tracked.values());
        int stride = terrain.ntc$quadBytes();
        worker = CompletableFuture.supplyAsync(() -> {
            var changes = new ArrayList<Change>();
            for (Entry entry : snapshot) {
                if (!includeNew && previous != null && camera.distance(entry.key) > 512 * 512
                        && previous.distance(entry.key) > 512 * 512) continue;
                Mesh sorted = TranslucentOrder.sort(entry.mesh, stride, entry.key, x, y, z);
                if (sorted != entry.mesh) changes.add(new Change(entry, sorted));
            }
            changes.sort(Comparator.comparingDouble(c -> camera.distance(c.original.key)));
            return changes;
        }, SORTER);
        return sent;
    }

    void close() {
        if (worker != null) worker.cancel(false);
        tracked.clear();
        pending.clear();
        bytes = 0;
    }
}
