package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

final class CacheStorage {
    private static final Logger LOGGER = LoggerFactory.getLogger("Nvidium Terrain Cache");
    private static final int MIB = 1024 * 1024;
    private static final int PENDING_ENTRIES = 4096;
    private static final int WARM_ENTRIES = 8192;
    private static final int READ_LIMIT = 4 * MIB;

    private record Key(CacheIdentity identity, long section) {}
    private static long diskGeneration;
    private static final class Update {
        final Mesh mesh;
        int retries;
        long published = -1;
        Update(Mesh mesh) { this.mesh = mesh; }
        int bytes() { return 96 + (mesh == null ? 0 : mesh.vertices().length); }
    }

    record Item(long key, Mesh mesh) {}
    record Batch(List<Item> items, int cursor) {}
    record Counters(long ramHits, long diskHits, long writtenBytes, long regionWrites, long droppedWrites) {}
    record Area(int x, int y, int z, int radius, int minY, int maxY, int vanillaRadius,
                List<BasePins.Pin> pins) {
        Area(int x, int y, int z, int radius, int minY, int maxY, int vanillaRadius) {
            this(x, y, z, radius, minY, maxY, vanillaRadius, List.of());
        }

        List<Integer> slots(Region region) {
            var slots = new ArrayList<Integer>();
            for (int slot = 0; slot < 256; slot++) {
                long key = region.key(slot);
                int sectionY = SectionPos.y(key);
                if (sectionY >= minY && sectionY <= maxY && Math.abs(SectionPos.x(key) - x) <= radius
                        && Math.abs(SectionPos.z(key) - z) <= radius) slots.add(slot);
            }
            slots.sort(Comparator.comparingLong(slot -> priority(region.key(slot))));
            return slots;
        }

        long priority(long key) {
            long d = CacheIdentity.distanceSquared(key, x, y, z);
            for (var pin : pins) if (pin.contains(key)) return d / 4;
            return d;
        }

        long priority(Region region) {
            long d = region.distanceSquared(x, y, z);
            for (var pin : pins) if (pin.intersects(region)) return d / 4;
            return d;
        }
    }
    private record DiskEntry(Path path, long modified, long bytes) {}

    private static final LinkedHashMap<Key, Update> PENDING = new LinkedHashMap<>();
    private static final LinkedHashMap<Key, Update> WARM = new LinkedHashMap<>(256, 0.75f, true);
    private static final LinkedHashMap<Key, Update> PORTAL = new LinkedHashMap<>(256, 0.75f, true);
    private static final Map<Path, Long> LAST_TRIM = new HashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService WRITER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "nvidium-terrain-cache-writer");
        thread.setDaemon(true);
        return thread;
    });
    private static final java.util.concurrent.ExecutorService READERS = Executors.newFixedThreadPool(2, task -> {
        var thread = new Thread(task, "nvidium-terrain-cache-reader");
        thread.setDaemon(true);
        return thread;
    });
    private static long pendingBytes;
    private static long warmBytes;
    private static long portalBytes;
    private static final long[] REGION_REVISIONS = new long[256];
    private static ScheduledFuture<?> scheduledFlush;
    private static long flushGeneration;
    private static final LongAdder RAM_HITS = new LongAdder();
    private static final LongAdder DISK_HITS = new LongAdder();
    private static final LongAdder WRITTEN = new LongAdder();
    private static final LongAdder REGION_WRITES = new LongAdder();
    private static final LongAdder DROPPED = new LongAdder();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                WRITER.submit(CacheStorage::flushAtShutdown).get(15, TimeUnit.SECONDS);
            } catch (Exception exception) {
                LOGGER.warn("Terrain cache shutdown flush did not finish", exception);
            }
        }, "nvidium-terrain-cache-shutdown"));
    }

    static boolean unchanged(Mesh a, Mesh b) {
        return a == b || (a != null && b != null && a.bounds() == b.bounds()
                && a.translucent() == b.translucent() && java.util.Arrays.equals(a.counts(), b.counts())
                && java.util.Arrays.equals(a.vertices(), b.vertices()));
    }

    static synchronized void record(CacheIdentity identity, long section, Mesh mesh) {
        Key key = new Key(identity, section);
        Update known = PENDING.get(key);
        boolean pending = known != null;
        if (!pending) known = PORTAL.get(key);
        if (known == null) known = WARM.get(key);
        if (known != null && (pending || known.published == diskGeneration)
                && unchanged(known.mesh, mesh)) return;
        Update update = new Update(mesh);
        REGION_REVISIONS[revisionSlot(identity, Region.of(section))]++;
        remember(key, update);
        var previous = PENDING.remove(key);
        if (previous != null) pendingBytes -= previous.bytes();
        // Maintain bounded memory under prolonged disk pressure.
        if (pendingBytes + update.bytes() <= pendingLimit() && PENDING.size() < PENDING_ENTRIES) {
            PENDING.put(key, update);
            pendingBytes += update.bytes();
        } else {
            DROPPED.increment();
        }
        scheduleFlush(pendingBytes >= pendingLimit() / 2 ? 0 : 900);
    }

    static synchronized void flushSoon() {
        scheduleFlush(0);
    }

    private static void scheduleFlush(int delayMs) {
        if (PENDING.isEmpty()) return;
        if (scheduledFlush != null) {
            if (scheduledFlush.getDelay(TimeUnit.MILLISECONDS) <= delayMs || !scheduledFlush.cancel(false)) return;
        }
        long generation = ++flushGeneration;
        scheduledFlush = WRITER.schedule(() -> flushScheduledBatch(generation), delayMs, TimeUnit.MILLISECONDS);
    }

    private static void flushScheduledBatch(long generation) {
        try {
            flushOne();
        } finally {
            synchronized (CacheStorage.class) {
                if (generation == flushGeneration) {
                    scheduledFlush = null;
                    scheduleFlush(pendingBytes >= pendingLimit() / 2 ? 0 : 90);
                }
            }
        }
    }

    private static void flushAtShutdown() {
        while (flushOne()) {
            // Drain the bounded queue at normal JVM exit.
        }
    }

    private static boolean flushOne() {
        Key first;
        Region region;
        var changes = new HashMap<Key, Update>();
        synchronized (CacheStorage.class) {
            if (PENDING.isEmpty()) return false;
            first = PENDING.firstEntry().getKey();
            region = Region.of(first.section);
            for (var entry : PENDING.entrySet()) {
                Key key = entry.getKey();
                if (key.identity.equals(first.identity) && Region.of(key.section).equals(region)) {
                    changes.put(key, entry.getValue());
                }
            }
        }
        boolean committed = false;
        long generation = diskGeneration;
        try {
            var sections = new HashMap<Integer, Mesh>();
            changes.forEach((key, update) -> sections.put(region.slot(key.section), update.mesh));
            long written = RegionFile.update(first.identity.directory().resolve(region.filename()), sections);
            committed = true;
            if (written > 0) {
                WRITTEN.add(written);
                REGION_WRITES.increment();
            }
            try {
                trimDisk(first.identity.root(), false);
            } catch (IOException exception) {
                LOGGER.debug("Could not trim cached terrain for {}", first.identity.root(), exception);
            }
        } catch (IOException | SecurityException exception) {
            LOGGER.warn("Could not persist terrain region {}", region, exception);
        } finally {
            boolean published = committed;
            synchronized (CacheStorage.class) {
                if (published) REGION_REVISIONS[revisionSlot(first.identity, region)]++;
                changes.forEach((key, update) -> {
                    if (published) update.published = generation;
                    if (PENDING.get(key) == update) {
                        PENDING.remove(key);
                        if (!published && update.retries < 2) {
                            update.retries++;
                            PENDING.put(key, update);
                        } else {
                            pendingBytes -= update.bytes();
                            if (!published) DROPPED.increment();
                        }
                    }
                });
            }
        }
        return true;
    }

    static CompletableFuture<Batch> read(CacheIdentity identity, Region region, Area area, int cursor) {
        return CompletableFuture.supplyAsync(() -> readBatch(identity, region, area, cursor), READERS);
    }

    static CompletableFuture<List<Region>> regions(CacheIdentity identity) {
        return CompletableFuture.supplyAsync(() -> {
            var regions = new HashSet<Region>();
            try (var files = Files.newDirectoryStream(identity.directory(), "*.ntc")) {
                for (Path file : files) {
                    Region region = Region.fromFilename(file.getFileName().toString());
                    if (region != null) regions.add(region);
                }
            } catch (java.nio.file.NoSuchFileException ignored) {
                // Recent regions can still be available in memory on the first visit.
            } catch (IOException exception) {
                LOGGER.debug("Could not list terrain regions for {}", identity.directory(), exception);
            }
            synchronized (CacheStorage.class) {
                addWarmRegions(identity, regions, WARM);
                addWarmRegions(identity, regions, PORTAL);
                addWarmRegions(identity, regions, PENDING);
            }
            return List.copyOf(regions);
        }, READERS);
    }

    private static void addWarmRegions(CacheIdentity identity, HashSet<Region> regions,
                                       Map<Key, Update> updates) {
        updates.forEach((key, update) -> {
            if (update.mesh != null && key.identity.equals(identity)) {
                Region region = Region.of(key.section);
                regions.add(region);
            }
        });
    }

    private static Batch readBatch(CacheIdentity identity, Region region, Area area, int cursor) {
        var slots = area.slots(region);
        Path file = identity.directory().resolve(region.filename());
        var items = new ArrayList<Item>();
        int bytes = 0;
        RegionFile disk = null;
        int revisionSlot = revisionSlot(identity, region);
        long snapshot;
        synchronized (CacheStorage.class) { snapshot = REGION_REVISIONS[revisionSlot]; }
        try {
            disk = RegionFile.open(file);
        } catch (IOException exception) {
            LOGGER.debug("Skipping unreadable terrain index {}", file, exception);
        }
        try (var archive = disk) {
            for (; cursor < slots.size() && bytes < READ_LIMIT; cursor++) {
                int slot = slots.get(cursor);
                long section = region.key(slot);
                try {
                    Mesh mesh = lookup(new Key(identity, section), archive, slot, revisionSlot, snapshot);
                    if (mesh != null) {
                        items.add(new Item(section, TranslucentOrder.prepare(mesh, identity.quadBytes(), section, area)));
                        bytes += mesh.vertices().length;
                    }
                } catch (IOException exception) {
                    LOGGER.debug("Skipping invalid cached terrain section {}", section, exception);
                }
            }
        } catch (IOException exception) {
            LOGGER.debug("Could not close terrain index {}", file, exception);
        }
        return new Batch(items, cursor < slots.size() ? cursor : -1);
    }

    private static int revisionSlot(CacheIdentity identity, Region region) {
        return (identity.hashCode() * 31 + region.hashCode()) & (REGION_REVISIONS.length - 1);
    }

    private static Mesh lookup(Key key, RegionFile disk, int slot, int revisionSlot, long snapshot) throws IOException {
        synchronized (CacheStorage.class) {
            var update = PENDING.get(key);
            if (update == null) update = PORTAL.get(key);
            if (update == null) update = WARM.get(key);
            if (update != null) {
                if (update.mesh != null) RAM_HITS.increment();
                return update.mesh;
            }
        }
        Mesh mesh = RegionFile.read(disk, slot, key.identity.quadBytes());
        if (mesh != null) DISK_HITS.increment();
        synchronized (CacheStorage.class) {
            var update = PENDING.get(key);
            if (update == null) update = PORTAL.get(key);
            if (update == null) update = WARM.get(key);
            if (update != null) return update.mesh;
            if (mesh != null && snapshot == REGION_REVISIONS[revisionSlot]) {
                var loaded = new Update(mesh);
                loaded.published = diskGeneration;
                remember(key, loaded);
            }
        }
        return mesh;
    }

    private static void remember(Key key, Update update) {
        if (PORTAL.containsKey(key)) {
            portalBytes += update.bytes() - PORTAL.put(key, update).bytes();
            enforceRamLimits();
            return;
        }
        var old = WARM.put(key, update);
        if (old != null) warmBytes -= old.bytes();
        warmBytes += update.bytes();
        enforceRamLimits();
    }

    private static long pendingLimit() {
        return CacheSettings.get().ramMiB() * (long) MIB / 3;
    }

    private static long portalLimit() {
        var settings = CacheSettings.get();
        return settings.warmDimensions() ? settings.ramMiB() * (long) MIB / 4 : 0;
    }

    private static void enforceRamLimits() {
        long limit = CacheSettings.get().ramMiB() * (long) MIB;
        long portalLimit = portalLimit();
        while (portalBytes > portalLimit || PORTAL.size() > WARM_ENTRIES / 2) {
            portalBytes -= PORTAL.pollFirstEntry().getValue().bytes();
        }
        long warmLimit = limit - portalLimit - Math.max(pendingLimit(), pendingBytes) - MovingTranslucency.reserve();
        while (!WARM.isEmpty() && (warmBytes > warmLimit || WARM.size() > WARM_ENTRIES)) {
            warmBytes -= WARM.pollFirstEntry().getValue().bytes();
        }
    }

    static void rememberExit(CacheIdentity identity, int x, int y, int z, int distance) {
        if (portalLimit() == 0) return;
        READERS.execute(() -> promoteAroundExit(identity, x, y, z, distance));
    }

    private static void promoteAroundExit(CacheIdentity identity, int x, int y, int z, int distance) {
        long share = portalLimit() / 2;
        if (share == 0) return;
        // Keep enough of the reserve free for the other side of the portal.
        var selected = new ArrayList<Key>();
        synchronized (CacheStorage.class) {
            for (Key key : WARM.keySet()) {
                if (nearExit(key, identity, x, z, distance)) selected.add(key);
            }
            for (Key key : PORTAL.keySet()) {
                if (nearExit(key, identity, x, z, distance)) selected.add(key);
            }
        }
        selected.sort(Comparator.comparingLong(key -> CacheIdentity.distanceSquared(key.section, x, y, z)));
        synchronized (CacheStorage.class) {
            var next = new LinkedHashMap<Key, Update>();
            long bytes = 0;
            for (Key key : selected) {
                Update update = PORTAL.get(key);
                if (update == null) update = WARM.get(key);
                if (update == null || bytes + update.bytes() > share) continue;
                next.put(key, update);
                bytes += update.bytes();
            }
            var previous = PORTAL.entrySet().iterator();
            while (previous.hasNext()) {
                var entry = previous.next();
                if (entry.getKey().identity.equals(identity)) {
                    portalBytes -= entry.getValue().bytes();
                    previous.remove();
                }
            }
            next.forEach((key, update) -> {
                if (WARM.remove(key) != null) warmBytes -= update.bytes();
                PORTAL.put(key, update);
                portalBytes += update.bytes();
            });
            enforceRamLimits();
        }
    }

    private static boolean nearExit(Key key, CacheIdentity identity, int x, int z, int distance) {
        return key.identity.equals(identity) && Math.abs(SectionPos.x(key.section) - x) <= distance
                && Math.abs(SectionPos.z(key.section) - z) <= distance;
    }

    static Counters counters() {
        return new Counters(RAM_HITS.sum(), DISK_HITS.sum(), WRITTEN.sum(), REGION_WRITES.sum(), DROPPED.sum());
    }

    static synchronized void applySettings() {
        enforceRamLimits();
        WRITER.execute(() -> {
            for (Path root : List.copyOf(LAST_TRIM.keySet())) {
                try {
                    trimDisk(root, true);
                } catch (IOException exception) {
                    LOGGER.debug("Could not apply the terrain disk budget to {}", root, exception);
                }
            }
        });
    }

    static CompletableFuture<Long> baseUsage(Path root, BasePins.Pin pin) {
        return CompletableFuture.supplyAsync(() -> {
            try (var files = Files.find(root, 2, (p, attrs) -> attrs.isRegularFile() && pin.protects(p))) {
                long bytes = 0;
                for (Path path : files.toList()) bytes += Files.size(path);
                return bytes;
            } catch (IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, WRITER);
    }

    static CompletableFuture<Long> diskUsage(Path root, boolean clearUnprotected) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return trimTo(root, clearUnprotected ? 0 : Long.MAX_VALUE);
            } catch (IOException e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, WRITER);
    }

    private static void trimDisk(Path root, boolean force) throws IOException {
        if (!Files.isDirectory(root)) return;
        long now = System.nanoTime();
        Long last = LAST_TRIM.get(root);
        if (!force && last != null && now - last < TimeUnit.SECONDS.toNanos(10)) return;
        LAST_TRIM.put(root, now);
        trimTo(root, CacheSettings.get().diskMiB() * (long) MIB);
    }

    static long trimTo(Path root, long limit) throws IOException {
        if (!Files.isDirectory(root)) return 0;
        var files = new ArrayList<DiskEntry>();
        long bytes = 0;
        try (var entries = Files.find(root, 2, (path, attrs) -> attrs.isRegularFile()
                && path.getFileName().toString().matches("-?\\d+_-?\\d+_-?\\d+\\.ntc(\\.tmp)?")
                && path.getParent().getFileName().toString().matches("[a-f0-9]{64}"))) {
            for (Path path : entries.toList()) {
                if (path.getFileName().toString().endsWith(".tmp")) {
                    // Only this writer performs replacements. These files survived an interrupted save.
                    Files.deleteIfExists(path);
                    continue;
                }
                long size = Files.size(path);
                bytes += size;
                files.add(new DiskEntry(path, Files.getLastModifiedTime(path).toMillis(), size));
            }
        }
        if (bytes <= limit) return bytes;
        files.sort(Comparator.comparingLong(DiskEntry::modified));
        synchronized (BasePins.class) {
            var pins = BasePins.load(root);
            boolean invalidated = false;
            for (DiskEntry file : files) {
                if (bytes <= limit) break;
                if (BasePins.protectedFile(file.path, pins)) continue;
                RegionFile.delete(file.path);
                if (!invalidated) {
                    synchronized (CacheStorage.class) {
                        diskGeneration++;
                        for (int i = 0; i < REGION_REVISIONS.length; i++) REGION_REVISIONS[i]++;
                    }
                    invalidated = true;
                }
                bytes -= file.bytes;
            }
        }
        // If the protected regions alone exceed the budget, preserve them.
        return bytes;
    }
}
