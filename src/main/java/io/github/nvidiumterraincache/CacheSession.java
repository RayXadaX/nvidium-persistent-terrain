package io.github.nvidiumterraincache;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.SectionPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.LongPredicate;

/** All session state is owned by the render thread. Workers only return immutable cache batches. */
public final class CacheSession {
    private static final Logger LOGGER = LoggerFactory.getLogger("Nvidium Terrain Cache");
    private static final int MAX_RADIUS = 128;
    private static final int FRAME_SECTIONS = 40;
    private static final long FRAME_NANOS = 1_500_000;
    private static final int PREFETCH_THRESHOLD = 2 * 1024 * 1024;
    private static final int MAX_READS = 2;

    // A cursor is only meaningful with the slot order of the original read.
    private record Request(Region region, int cursor, CacheStorage.Area source) {
        Request(Region region, int cursor) { this(region, cursor, null); }
    }
    private final HashSet<Region> known = new HashSet<>();
    private double travelX, travelZ;
    private long lastTravel;
    private int usedMiB;

    private final MovingTranslucency translucency = new MovingTranslucency();
    private double eyeX, eyeY, eyeZ;
    public boolean isProvisional(long key) { return provisional.containsKey(key); }
    void frameState(int used, double x, double y, double z) {
        usedMiB = used;
        eyeX = x;
        eyeY = y;
        eyeZ = z;
    }

    static long memoryBudget(int maxMiB, int usedMiB, long cachedMiB, int capMiB) {
        long live = Math.max(0, usedMiB - cachedMiB);
        long free = Math.max(0, maxMiB - live - 128);
        return Math.min(Math.min(capMiB, maxMiB / 4L), free);
    }
    private record PendingRead(Request request, CompletableFuture<CacheStorage.Batch> result) {}

    final CacheIdentity identity;
    static CacheSession active;
    List<BasePins.Pin> pins = List.of();
    long restoredCount() { return restored; }
    long limitMiB;
    long usedMiB() { return gpuBytes >> 20; }
    int radius() { return radius; }

    private final TerrainAccess terrain;
    private final int minY;
    private final int maxY;
    private final ArrayDeque<Request> requests = new ArrayDeque<>();
    private final ArrayDeque<CacheStorage.Item> ready = new ArrayDeque<>();
    private final LongOpenHashSet authoritative = new LongOpenHashSet();
    private final LongOpenHashSet attempted = new LongOpenHashSet();
    private final LongOpenHashSet displaced = new LongOpenHashSet();
    private final Long2IntOpenHashMap provisional = new Long2IntOpenHashMap();
    private final UploadPacing pacing = new UploadPacing();
    private final CacheStorage.Counters initialCounters = CacheStorage.counters();
    private final ArrayDeque<PendingRead> reading = new ArrayDeque<>();
    private CompletableFuture<List<Region>> catalog;
    private CacheStorage.Area area;
    private boolean planned;
    private int readyBytes;
    private int x;
    private int y;
    private int z;
    private int radius;
    private long gpuBytes;
    private long restored;
    private long restoredBeyondVanilla;
    private long translucentSections;
    private long distantTranslucentSections;
    private final LongOpenHashSet readyKeys = new LongOpenHashSet();
    private ViewPriority view = ViewPriority.NONE;
    private long lastOrder;
    private long lastEviction;
    private double lastRejected = Double.POSITIVE_INFINITY;
    private long rejectedUntil;

    CacheSession(CacheIdentity identity, TerrainAccess terrain, int minY, int maxY) {
        this.identity = identity;
        this.terrain = terrain;
        this.minY = minY;
        this.maxY = maxY;
        LOGGER.info("Opened persistent Nvidium terrain cache at {}", identity.directory());
    }

    public void realBuild(long key) {
        if (!planned || near(key, radius + 8)) authoritative.add(key);
        translucency.remove(key);
        gpuBytes -= provisional.remove(key);
        displaced.remove(key);
        pacing.liveBuild();
    }

    public void record(long key, Mesh mesh) {
        if (mesh != null) known.add(Region.of(key));
        CacheStorage.record(identity, key, mesh);
    }

    public void removed(long key) {
        translucency.remove(key);
        int bytes = provisional.remove(key);
        if (bytes > 0) {
            gpuBytes -= bytes;
            displaced.add(key);
        }
    }

    boolean render(int cameraX, int cameraY, int cameraZ, int renderDistance, int nvidiumKeepDistance,
                   int availableMiB, boolean gpuAvailable, ViewPriority direction, LongPredicate alreadyBuilt) {
        var settings = CacheSettings.get();
        long start = System.nanoTime();
        int frameBytes = pacing.next(settings, start);
        int normalRadius = Math.clamp(renderDistance, 2, MAX_RADIUS);
        int requestedRadius = Math.min(settings.radius(), restoreRadius(normalRadius, nvidiumKeepDistance));
        if (!planned || area.pins() != pins
                || requestedRadius != radius || Math.abs(cameraX - x) >= 3
                || normalRadius != area.vanillaRadius() || Math.abs(cameraZ - z) >= 3
                || Math.abs(cameraY - y) >= 8) {
            double distance = Math.hypot(cameraX - x, cameraZ - z);
            if (planned && distance >= 3 && distance < 24) {
                travelX = (cameraX - x) / distance;
                travelZ = (cameraZ - z) / distance;
                lastTravel = start;
            } else if (distance >= 24) travelX = travelZ = 0;
            view = direction;
            plan(cameraX, cameraY, cameraZ, requestedRadius, normalRadius);
        } else if (start - lastOrder >= 180_000_000L && direction.turnedFrom(view)) {
            view = direction;
            lastOrder = start;
            rejectedUntil = 0;
            revisitDisplaced();
            orderRequests();
            orderReady();
        }

        if ((travelX != 0 || travelZ != 0) && start - lastTravel > 2_000_000_000L) {
            travelX = travelZ = 0;
            orderRequests();
        }
        if (catalog != null && catalog.isDone()) finishCatalog();
        for (var it = reading.iterator(); it.hasNext();) {
            var pending = it.next();
            if (pending.result.isDone()) {
                it.remove();
                finishRead(pending);
            }
        }
        long gpuLimit = memoryBudget(availableMiB, usedMiB, gpuBytes >> 20, settings.vramMiB()) * 1024 * 1024;
        limitMiB = gpuLimit >> 20;
        if (!gpuAvailable || gpuBytes > gpuLimit) {
            if (start - lastEviction >= 40_000_000L && evict(Double.NEGATIVE_INFINITY)) lastEviction = start;
            return false;
        }

        int count = 0;
        int bytes = translucency.update(terrain, eyeX, eyeY, eyeZ, start, frameBytes);
        while (!ready.isEmpty() && count < FRAME_SECTIONS && bytes < frameBytes
                && System.nanoTime() - start < FRAME_NANOS) {
            long key = ready.peek().key();
            var mesh = ready.peek().mesh();
            int size = mesh.vertices().length;
            if (bytes > 0 && bytes + size > frameBytes) break;
            if (size > gpuLimit || !near(key, radius) || authoritative.contains(key)
                    || attempted.contains(key) || alreadyBuilt.test(key)) {
                removeReady();
                continue;
            }
            if (gpuBytes + size > gpuLimit) {
                double threshold = score(key) + 48;
                // A failed scan also rules out less valuable candidates. Do not stall
                // all subsequent rings for 40 ms on every rejected section.
                boolean ruledOut = start < rejectedUntil && threshold >= lastRejected;
                if (!ruledOut && start - lastEviction < 8_000_000L) break;
                if (!ruledOut && evict(threshold)) {
                    lastEviction = start;
                    // Finish Nvidium's pending buffer work before considering another eviction.
                    if (gpuBytes + size > gpuLimit) break;
                } else {
                    if (!ruledOut) {
                        lastRejected = threshold;
                        rejectedUntil = start + 40_000_000L;
                    }
                    displaced.add(key);
                    attempted.add(key);
                    removeReady();
                    continue;
                }
            }
            removeReady();
            attempted.add(key);
            if (terrain.ntc$restore(key, mesh)) {
                provisional.put(key, size);
                gpuBytes += size;
                bytes += size;
                count++;
                restored++;
                if (mesh.translucent() != 0) {
                    translucency.track(key, mesh, identity.quadBytes());
                    translucentSections++;
                    if (!near(key, normalRadius)) distantTranslucentSections++;
                }
                pacing.uploaded(!near(key, normalRadius));
                if (restored == 1) LOGGER.info("Restoring cached terrain within {} chunks in this dimension", radius);
                if (!near(key, normalRadius) && ++restoredBeyondVanilla == 1) {
                    LOGGER.info("Restored terrain beyond vanilla distance at section {}, {}, {}",
                            SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
                }
            }
        }
        while (reading.size() < MAX_READS && readyBytes < PREFETCH_THRESHOLD && !requests.isEmpty()) {
            Request request = requests.remove();
            if (request.source == null) request = new Request(request.region, 0, area);
            reading.add(new PendingRead(request, CacheStorage.read(identity, request.region, request.source, request.cursor)));
        }
        return bytes > 0;
    }

    private void removeReady() {
        var item = ready.remove();
        readyKeys.remove(item.key());
        readyBytes -= item.mesh().vertices().length;
    }

    private double score(long key) {
        return view.score(key, area);
    }

    private boolean evict(double threshold) {
        long candidate = 0;
        double worst = threshold;
        for (var it = provisional.keySet().iterator(); it.hasNext();) {
            long key = it.nextLong();
            double score = score(key);
            if (score > worst) {
                candidate = key;
                worst = score;
            }
        }
        if (worst == threshold) return false;
        terrain.ntc$remove(candidate);
        return true;
    }

    private void revisitDisplaced() {
        var regions = new HashSet<Region>();
        for (var it = displaced.iterator(); it.hasNext();) {
            long key = it.nextLong();
            if (near(key, radius) && view.penalty(key, area) == 0) {
                regions.add(Region.of(key));
                attempted.remove(key);
                it.remove();
            }
        }
        if (!regions.isEmpty()) {
            requests.removeIf(request -> regions.contains(request.region));
            for (Region region : regions) requests.add(new Request(region, 0));
        }
    }

    // Four-chunk horizontal rings. Vertical distance, visibility, pins and movement
    // choose between candidates in a ring rather than skipping nearby surface terrain.
    static double ring(int dx, int dz, double weight) {
        return Math.floor(Math.hypot(dx, dz) / 4) + weight / (weight + 64);
    }

    private double readScore(Request request) {
        Region r = request.region;
        int dx = Math.clamp(x, r.x() * 8, r.x() * 8 + 7) - x;
        int dz = Math.clamp(z, r.z() * 8, r.z() * 8 + 7) - z;
        double cost = view.score(r, area);
        if (travelX * dx + travelZ * dz > Math.hypot(dx, dz) * .6) cost *= .6;
        return ring(dx, dz, cost);
    }

    private void orderRequests() {
        var ordered = new ArrayList<>(requests);
        ordered.sort(Comparator.comparingDouble(this::readScore));
        requests.clear();
        requests.addAll(ordered);
    }

    private void orderReady() {
        var ordered = new ArrayList<>(ready);
        ordered.sort(Comparator.comparingDouble(item -> ring(SectionPos.x(item.key()) - x,
                SectionPos.z(item.key()) - z, score(item.key()))));
        ready.clear();
        ready.addAll(ordered);
    }

    static int restoreRadius(int normalRadius, int keepDistance) {
        // Nvidium uses 32 as the Vanilla sentinel and 257 for Keep All.
        return keepDistance == 32 ? normalRadius : Math.clamp(keepDistance, normalRadius, MAX_RADIUS);
    }

    private void finishCatalog() {
        try {
            var regions = catalog.join();
            known.addAll(regions);
            expand(null);
            LOGGER.debug("Found {} cached regions within {} chunks", regions.size(), radius);
        } catch (CompletionException exception) {
            LOGGER.debug("Could not index cached terrain", exception);
        } finally {
            catalog = null;
        }
    }

    private void finishRead(PendingRead pending) {
        try {
            var batch = pending.result.join();
            for (var item : batch.items()) {
                if (!near(item.key(), radius) || authoritative.contains(item.key()) || attempted.contains(item.key())) continue;
                if (!readyKeys.add(item.key())) continue;
                ready.add(item);
                readyBytes += item.mesh().vertices().length;
            }
            orderReady();
            if (batch.cursor() >= 0 && pending.request.region.intersects(area)) {
                Region region = pending.request.region;
                boolean alreadyQueued = requests.stream().anyMatch(request -> request.region.equals(region));
                if (!alreadyQueued) {
                    requests.add(new Request(region, batch.cursor(), pending.request.source));
                    orderRequests();
                }
            }
        } catch (CompletionException exception) {
            LOGGER.debug("Terrain prefetch failed", exception);
        }
    }

    private void cancelReads() {
        for (PendingRead pending : reading) pending.result.cancel(false);
        reading.clear();
        ready.clear();
        readyKeys.clear();
        readyBytes = 0;
    }

    private void plan(int cameraX, int cameraY, int cameraZ, int newRadius, int normalRadius) {
        rejectedUntil = 0;
        CacheStorage.Area previous = area;
        planned = true;
        x = cameraX;
        y = cameraY;
        z = cameraZ;
        radius = newRadius;
        area = new CacheStorage.Area(x, y, z, radius, minY, maxY, normalRadius, pins);
        requests.removeIf(req -> !req.region.intersects(area));
        reading.removeIf(p -> {
            if (p.request.region.intersects(area)) return false;
            p.result.cancel(false);
            return true;
        });
        ready.removeIf(item -> {
            if (near(item.key(), radius)) return false;
            readyKeys.remove(item.key());
            readyBytes -= item.mesh().vertices().length;
            return true;
        });
        orderReady();
        authoritative.removeIf((long key) -> !near(key, radius + 8));
        attempted.removeIf((long key) -> !near(key, radius + 3));
        for (long key : provisional.keySet().toLongArray()) {
            if (!near(key, radius + 2)) {
                terrain.ntc$remove(key);
                attempted.remove(key);
            }
        }
        displaced.removeIf((long key) -> !near(key, radius + 3));

        revisitDisplaced();
        if (previous == null) catalog = CacheStorage.regions(identity);
        else if (catalog == null) expand(previous);
    }

    private void expand(CacheStorage.Area previous) {
        var queued = new HashSet<Region>();
        for (var request : requests) if (request.cursor == 0) queued.add(request.region);
        for (Region region : known) {
            if (region.gainsCoverage(previous, area) && queued.add(region)) {
                requests.add(new Request(region, 0));
            }
        }
        orderRequests();
    }

    private boolean near(long key, int horizontal) {
        return Math.abs(SectionPos.x(key) - x) <= horizontal
                && Math.abs(SectionPos.z(key) - z) <= horizontal;
    }

    void close(boolean removeProvisional) {
        if (active == this) active = null;
        translucency.close();
        cancelReads();
        if (catalog != null) catalog.cancel(false);
        requests.clear();
        if (removeProvisional) {
            for (long key : provisional.keySet().toLongArray()) terrain.ntc$remove(key);
        }
        if (planned) CacheStorage.rememberExit(identity, x, y, z, Math.min(radius, area.vanillaRadius() + 8));
        CacheStorage.flushSoon();
        LOGGER.info("Closed Nvidium terrain cache after restoring {} sections ({} beyond vanilla distance)",
                restored, restoredBeyondVanilla);
        LOGGER.info("Restored {} sections with translucency ({} beyond vanilla distance)",
                translucentSections, distantTranslucentSections);
        if (CacheSettings.get().statistics()) {
            var counters = CacheStorage.counters();
            LOGGER.info("Terrain cache: {}; {}; RAM hits {}; disk hits {}; written {} KiB across {} regions; dropped writes {}",
                    pacing.latency(), pacing.frameStats(), counters.ramHits() - initialCounters.ramHits(),
                    counters.diskHits() - initialCounters.diskHits(), (counters.writtenBytes() - initialCounters.writtenBytes()) / 1024,
                    counters.regionWrites() - initialCounters.regionWrites(), counters.droppedWrites() - initialCounters.droppedWrites());
        }
    }

    void committed(long elapsedNs) {
        pacing.committed(elapsedNs);
    }

    void debugInfo(BiConsumer<String, String> lines) {
        if (!CacheSettings.get().statistics()) return;
        lines.accept("Terrain cache", restored + " restored, " + gpuBytes / (1024 * 1024)
                + " MiB provisional, " + pacing.latency());
        lines.accept("Terrain frames", pacing.frameStats());
    }
}
