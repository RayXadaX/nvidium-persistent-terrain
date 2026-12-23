package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

public final class StorageChecks {
    private static final int QUAD_BYTES = 64;

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ntc-storage-checks");
        try {
            regionRoundTrip(root);
            incrementalRegion(root);
            interruptedCommit(root);
            compactWhileReading(root);
            invalidPayload();
            translucentRoundTrip(root);
            partitionsAndPaging(root);
            warmOverlay(root);
            provisionalLifetime(root);
            uploadPressure();
            adjacentUploads();
            videoSettings(root);
            protection(root.resolve("bases"));
            multipleBases(root.resolve("many"));
            incrementalPlanning();
            movingWater();
            System.out.println("Terrain cache storage and session checks passed");
        } finally {
            // Clean only paths created by this check.
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static void regionRoundTrip(Path root) throws Exception {
        Path file = root.resolve("round-trip.ntc");
        Mesh first = mesh(4, 1);
        Mesh second = mesh(20, 2);
        Mesh replacement = mesh(12, 3);
        RegionFile.update(file, Map.of(0, first, 255, second));
        try (var zip = RegionFile.open(file)) {
            equivalent(first, RegionFile.read(zip, 0, QUAD_BYTES));
            equivalent(second, RegionFile.read(zip, 255, QUAD_BYTES));
            check(RegionFile.read(zip, 1, QUAD_BYTES) == null, "missing section");
        }
        RegionFile.update(file, Map.of(0, replacement));
        try (var zip = RegionFile.open(file)) {
            equivalent(replacement, RegionFile.read(zip, 0, QUAD_BYTES));
            equivalent(second, RegionFile.read(zip, 255, QUAD_BYTES));
        }
        var deletions = new HashMap<Integer, Mesh>();
        deletions.put(0, null);
        RegionFile.update(file, deletions);
        try (var zip = RegionFile.open(file)) {
            check(RegionFile.read(zip, 0, QUAD_BYTES) == null, "deleted section");
            equivalent(second, RegionFile.read(zip, 255, QUAD_BYTES));
        }
        deletions.put(255, null);
        RegionFile.update(file, deletions);
        check(!Files.exists(file), "empty region removed");

        Files.write(file, new byte[]{0, 0, 0});
        RegionFile.update(file, Map.of(255, second));
        try (var zip = RegionFile.open(file)) {
            equivalent(second, RegionFile.read(zip, 255, QUAD_BYTES));
        }
    }

    private static void incrementalRegion(Path root) throws Exception {
        Path file = root.resolve("upgrade.ntc");
        Mesh untouched = mesh(24_000, 11);
        Mesh before = mesh(32, 13);
        Mesh after = mesh(64, 14);
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(file))) {
            writeLegacy(zip, 0, before);
            writeLegacy(zip, 15, untouched);
        }
        java.util.concurrent.CompletableFuture<Void> migration;
        try (var legacy = RegionFile.open(file)) {
            equivalent(before, RegionFile.read(legacy, 0, QUAD_BYTES));
            migration = updateInBackground(file, 0, after);
            awaitReplacement(file, migration);
            equivalent(before, RegionFile.read(legacy, 0, QUAD_BYTES));
        }
        migration.get(5, TimeUnit.SECONDS);
        long initial = Files.size(file);
        long written = RegionFile.update(file, Map.of(0, before), MeshCompression.LZ4);
        long growth = Files.size(file) - initial;
        check(growth > 0 && written > growth && written - growth < 8192 && written < initial / 10,
                "single section appends its payload and index without rewriting neighbors");
        check(RegionFile.update(file, Map.of(0, before), MeshCompression.LZ4) == 0, "identical writes are skipped");
        try (var upgraded = RegionFile.open(file)) {
            equivalent(before, RegionFile.read(upgraded, 0, QUAD_BYTES));
            equivalent(untouched, RegionFile.read(upgraded, 15, QUAD_BYTES));
        }
        System.out.printf(java.util.Locale.ROOT, "Incremental fixture: %,d bytes written for a %,d-byte region%n",
                written, initial);
    }

    private static void writeLegacy(java.util.zip.ZipOutputStream zip, int slot, Mesh mesh) throws IOException {
        byte[] bytes = MeshCompression.encode(MeshCompression.serialize(mesh), MeshCompression.DEFLATE);
        var crc = new java.util.zip.CRC32();
        crc.update(bytes);
        var entry = new java.util.zip.ZipEntry(Integer.toString(slot));
        entry.setMethod(java.util.zip.ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void interruptedCommit(Path root) throws Exception {
        Path file = root.resolve("torn.ntc");
        Mesh old = mesh(4, 15);
        Mesh next = mesh(8, 16);
        RegionFile.update(file, Map.of(0, old));
        RegionFile.update(file, Map.of(0, next));
        try (var channel = FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE)) {
            // Generation 2 writes the first index; invalidate its recorded generation without updating its CRC.
            channel.write(ByteBuffer.wrap(new byte[]{42}), Integer.BYTES);
        }
        try (var recovered = RegionFile.open(file)) {
            equivalent(old, RegionFile.read(recovered, 0, QUAD_BYTES));
        }
        RegionFile.update(file, Map.of(5, next), MeshCompression.LZ4);
        try (var channel = FileChannel.open(file, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
            long lastByte = channel.size() - 1;
            var original = ByteBuffer.allocate(1);
            check(channel.read(original, lastByte) == 1, "test payload is present");
            channel.write(ByteBuffer.wrap(new byte[]{(byte) (original.array()[0] ^ 1)}), lastByte);
        }
        try (var damaged = RegionFile.open(file)) {
            equivalent(old, RegionFile.read(damaged, 0, QUAD_BYTES));
            try {
                RegionFile.read(damaged, 5, QUAD_BYTES);
                throw new AssertionError("damaged payload accepted");
            } catch (IOException expected) {
                // A corrupt section must not prevent reads of its neighbors.
            }
        }
        RegionFile.update(file, Map.of(5, next), MeshCompression.LZ4);
        try (var repaired = RegionFile.open(file)) {
            equivalent(next, RegionFile.read(repaired, 5, QUAD_BYTES));
        }
    }

    private static void compactWhileReading(Path root) throws Exception {
        Path file = root.resolve("compact.ntc");
        Mesh original = mesh(28_000, 17);
        Mesh smaller = mesh(4_000, 18);
        RegionFile.update(file, Map.of(0, original), MeshCompression.LZ4);
        long initial = Files.size(file);
        java.util.concurrent.CompletableFuture<Void> compaction;
        try (var snapshot = RegionFile.open(file)) {
            compaction = updateInBackground(file, 0, smaller);
            awaitReplacement(file, compaction);
            equivalent(original, RegionFile.read(snapshot, 0, QUAD_BYTES));
        }
        compaction.get(5, TimeUnit.SECONDS);
        RegionFile.update(file, Map.of(3, mesh(1, 19)), MeshCompression.LZ4);
        check(Files.size(file) < initial / 2, "obsolete payloads were compacted");
        try (var latest = RegionFile.open(file)) {
            equivalent(smaller, RegionFile.read(latest, 0, QUAD_BYTES));
        }
    }

    private static void awaitReplacement(Path file, java.util.concurrent.CompletableFuture<Void> update)
            throws InterruptedException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!Files.exists(temporary) && !update.isDone() && System.nanoTime() < deadline) Thread.sleep(5);
        check(Files.exists(temporary) && !update.isDone(), "replacement waits for the open reader, not its encoding");
    }

    private static java.util.concurrent.CompletableFuture<Void> updateInBackground(Path file, int slot, Mesh mesh) {
        return java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                RegionFile.update(file, Map.of(slot, mesh), MeshCompression.LZ4);
            } catch (IOException exception) {
                throw new java.util.concurrent.CompletionException(exception);
            }
        });
    }

    private static void translucentRoundTrip(Path root) throws Exception {
        for (int stride : new int[]{64, 80}) {
            byte[] vertices = new byte[3 * stride];
            var buffer = ByteBuffer.wrap(vertices).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int v = 0; v < 4; v++) {
                int offset = stride + v * stride / 4;
                if (stride == 64) buffer.putShort(offset, (short) (20 * 2048));
                else buffer.putInt(offset, 640);
            }
            vertices[2 * stride] = 42;
            var mixed = new Mesh(1, new int[]{1, 0, 0, 0, 0, 0, 0}, vertices, 2);
            var water = new Mesh(0, new int[7], new byte[stride], 1);
            var solid = new Mesh(0, new int[]{1, 0, 0, 0, 0, 0, 0}, new byte[stride]);
            for (int codec : new int[]{MeshCompression.DEFLATE, MeshCompression.LZ4}) {
                Path file = root.resolve("mixed-" + stride + "-" + codec + ".ntc");
                RegionFile.update(file, Map.of(0, mixed, 1, water, 2, solid), codec);
                try (var archive = RegionFile.open(file)) {
                    equivalent(mixed, RegionFile.read(archive, 0, stride));
                    equivalent(water, RegionFile.read(archive, 1, stride));
                    equivalent(solid, RegionFile.read(archive, 2, stride));
                }
            }
            var area = new CacheStorage.Area(0, 0, 0, 64, -4, 19, 5);
            var sorted = TranslucentOrder.prepare(mixed, stride, SectionPos.asLong(5, 0, 0), area);
            check(sorted.quads() == 3 && sorted.translucent() == 2
                    && Arrays.equals(sorted.vertices(), 0, stride, vertices, stride, stride * 2)
                    && sorted.vertices()[stride * 2] == 42 && sorted != mixed,
                    "order water and glass without changing the shared mesh or solid geometry");
            byte[] bad = MeshCompression.serialize(mixed);
            ByteBuffer.wrap(bad).putInt(4, Integer.MAX_VALUE);
            try {
                Mesh.read(new DataInputStream(new ByteArrayInputStream(bad)), stride);
                throw new AssertionError("invalid translucent count accepted");
            } catch (IOException expected) {
                // Reject corrupt dimensions before allocating or uploading geometry.
            }
        }
    }

    private static void invalidPayload() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            mesh(10, 5).write(output);
        }
        byte[] payload = bytes.toByteArray();
        byte[][] malformed = {Arrays.copyOf(payload, payload.length - 1),
                Arrays.copyOf(payload, payload.length + 1), payload.clone()};
        malformed[2][18] = 127;
        for (byte[] bad : malformed) {
            try {
                Mesh.read(new DataInputStream(new ByteArrayInputStream(bad)), QUAD_BYTES);
                throw new AssertionError("invalid section accepted");
            } catch (IOException expected) {
                // The section is rejected without allocating an unbounded buffer.
            }
        }
    }

    private static void partitionsAndPaging(Path root) throws Exception {
        long key = SectionPos.asLong(-5, -2, -8);
        Region region = Region.of(key);
        check(region.key(region.slot(key)) == key, "negative coordinates round trip");
        var first = new CacheIdentity(root, root.resolve("dimension-one"), QUAD_BYTES);
        var second = new CacheIdentity(root, root.resolve("dimension-two"), QUAD_BYTES);
        var source = Map.of(0, mesh(31_000, 0), 2, mesh(31_000, 2),
                8, mesh(31_000, 8), 12, mesh(31_000, 12));
        RegionFile.update(first.directory().resolve(region.filename()), source);
        var area = new CacheStorage.Area(-8, -4, -8, 8, -4, -1, 8);
        var result = new ArrayList<CacheStorage.Item>();
        int cursor = 0;
        int batches = 0;
        do {
            var batch = CacheStorage.read(first, region, area, cursor).get(5, TimeUnit.SECONDS);
            result.addAll(batch.items());
            cursor = batch.cursor();
            batches++;
        } while (cursor >= 0);
        check(batches > 1 && result.size() == source.size(), "bounded reads resume without losing sections");
        check(result.getFirst().key() == region.key(0), "nearest section read first");
        for (var entry : result) equivalent(source.get(region.slot(entry.key())), entry.mesh());
        check(CacheStorage.read(second, region, area, 0).get(5, TimeUnit.SECONDS).items().isEmpty(),
                "isolated dimension");
    }

    private static void warmOverlay(Path root) throws Exception {
        var identity = new CacheIdentity(root, root.resolve("warm"), QUAD_BYTES);
        var region = new Region(0, 0, 0);
        var area = new CacheStorage.Area(0, 0, 0, 2, 0, 3, 2);
        long key = region.key(0);
        Mesh before = mesh(4, 1);
        Mesh after = mesh(8, 2);
        RegionFile.update(identity.directory().resolve(region.filename()), Map.of(0, before));
        CacheStorage.record(identity, key, after);
        var batch = CacheStorage.read(identity, region, area, 0).get(5, TimeUnit.SECONDS);
        equivalent(after, batch.items().getFirst().mesh());
        CacheStorage.record(identity, key, null);
        batch = CacheStorage.read(identity, region, area, 0).get(5, TimeUnit.SECONDS);
        check(batch.items().isEmpty(), "empty real build suppresses disk data");
        Path regionPath = identity.directory().resolve(region.filename());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Files.exists(regionPath) && System.nanoTime() < deadline) Thread.sleep(25);
        check(!Files.exists(regionPath), "queued deletion reaches disk");
    }

    private static void provisionalLifetime(Path root) throws Exception {
        var identity = new CacheIdentity(root, root.resolve("provisional"), QUAD_BYTES);
        var region = new Region(4, 0, 0);
        long live = region.key(0);
        long built = region.key(1);
        long cached = region.key(2);
        RegionFile.update(identity.directory().resolve(region.filename()),
                Map.of(0, mesh(4, 0), 1, mesh(4, 1), 2, mesh(4, 2)));
        var terrain = new FakeTerrain();
        var session = new CacheSession(identity, terrain, 0, 3);
        terrain.ntc$bind(session);
        session.realBuild(live);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!terrain.installed.contains(cached) && System.nanoTime() < deadline) {
            session.render(0, 18, 0, 16, 67, 2048, true, ViewPriority.NONE, key -> key == built);
            Thread.sleep(10);
        }
        check(terrain.installed.equals(java.util.Set.of(cached)), "real builds take precedence over cached sections");
        session.render(128, 18, 0, 16, 67, 2048, true, ViewPriority.NONE, ignored -> false);
        check(terrain.installed.isEmpty(), "provisional terrain removed after moving out of range");
        session.close(true);
    }

    private static void uploadPressure() {
        var pacing = new UploadPacing();
        var config = CacheSettings.DEFAULT;
        long now = 1_000_000_000L;
        int before = pacing.next(config, now);
        pacing.committed(3_000_000);
        int reduced = pacing.next(config, now + 16_000_000);
        check(reduced < before, "an expensive upload reduces the next frame's budget");
        check(pacing.next(config, now + 32_000_000) > reduced, "the budget recovers when frames are stable");
        var area = new CacheStorage.Area(0, 8, 0, 67, -4, 19, 16);
        var view = new ViewPriority(1, 0, 0);
        long behind = SectionPos.asLong(-6, 8, 0);
        long ahead = SectionPos.asLong(6, 8, 0);
        long far = SectionPos.asLong(32, 8, 0);
        check(view.score(behind, area) < view.score(far, area), "nearby terrain precedes distant visible terrain");
        check(view.score(ahead, area) < view.score(behind, area), "camera breaks equal-distance ties");
        check(view.score(Region.of(behind), area) < view.score(Region.of(far), area), "near regions read first");
        check(area.priority(ahead) < area.priority(far), "normal render distance does not delay nearby slots");
        check(view.penalty(SectionPos.asLong(32, 8, 0), area) == 0
                && view.penalty(SectionPos.asLong(-32, 8, 0), area) > 0, "the facing direction is prioritized");
    }

    private static void adjacentUploads() {
        var copies = new AdjacentCopies();
        var calls = new ArrayList<String>();
        AdjacentCopies.Copy copy = (source, target, from, to, bytes) ->
                calls.add(source + ":" + target + ":" + from + ":" + to + ":" + bytes);
        copies.enqueue(1, 2, 0, 128, 64, copy);
        copies.enqueue(1, 2, 64, 192, 32, copy);
        copies.enqueue(1, 2, 100, 224, 16, copy);
        copies.enqueue(1, 3, 116, 240, 16, copy);
        copies.flush();
        check(calls.equals(java.util.List.of("1:2:0:128:96", "1:2:100:224:16", "1:3:116:240:16")),
                "only consecutive copies with contiguous ranges and matching buffers are merged");
    }

    private static void videoSettings(Path root) throws IOException {
        var file = root.resolve("settings.json");
        Files.writeString(file, "{\"vramMiB\": 9999, \"enabled\": false}");
        var value = CacheSettings.read(file);
        check(!value.enabled() && value.vramMiB() == 2048, "old settings and slider bounds");
        check(value.diskMiB() == CacheSettings.DEFAULT.diskMiB(), "missing settings keep their defaults");
        CacheSettings.write(file, value);
        check(value.equals(CacheSettings.read(file)), "settings saved and loaded");

        var builder = new net.caffeinemc.mods.sodium.client.config.builder.ConfigBuilderImpl(
                id -> new net.caffeinemc.mods.sodium.client.config.ConfigManager.ModMetadata("Nvidium Terrain Cache", "0.2.0"),
                "nvidium_terrain_cache");
        new CacheOptions().register(builder, value);
        var panel = builder.build().iterator().next();
        int controls = panel.pages().stream().flatMap(page -> page.groups().stream())
                .mapToInt(group -> group.options().size()).sum();
        check(controls == 18, "Sodium configuration panel registers all options");
    }

    private static void protection(Path root) throws Exception {
        String dimension = "minecraft:overworld";
        String folder = "a".repeat(64);
        Path overworld = Files.createDirectories(root.resolve(folder));
        Path nether = Files.createDirectories(root.resolve("b".repeat(64)));
        var pin = new BasePins.Pin(folder, -1, 0, "Home", 16, java.util.List.of());
        BasePins.set(root, dimension, java.util.List.of(pin));
        var same = BasePins.load(root).get(dimension).getFirst();
        check(pin.equals(same), "negative base coordinates persist");
        long edge = SectionPos.asLong(15, -3, 0);
        check(pin.contains(edge) && !pin.contains(SectionPos.asLong(15, 2, 1)),
                "circular protection across heights");
        var area = new CacheStorage.Area(20, 0, 0, 64, -4, 19, 5, java.util.List.of(pin));
        check(area.priority(SectionPos.asLong(15, 0, 0)) < area.priority(SectionPos.asLong(25, 0, 0)),
                "base wins at equal distances");
        Path keep = Files.write(overworld.resolve(Region.of(edge).filename()), new byte[10]);
        Path away = Files.write(overworld.resolve("9_0_9.ntc"), new byte[20]);
        Path other = Files.write(nether.resolve(keep.getFileName()), new byte[30]);
        check(CacheStorage.trimTo(root, 1) == 10 && Files.exists(keep)
                && !Files.exists(away) && !Files.exists(other), "only the pinned dimension survives pressure");
        BasePins.set(root, dimension, java.util.List.of());
        check(CacheStorage.trimTo(root, 0) == 0 && !Files.exists(keep), "unpin allows cleanup");
        Path cfg = root.resolve("test.json");
        Files.writeString(cfg, "{\"nether\":false,\"other\":false,\"radius\":77}");
        var old = CacheSettings.read(cfg);
        check(old.effective().radius() == 77 && old.profile() == CacheSettings.Profile.CUSTOM,
                "existing settings keep manual limits");
        check(old.allows(dimension) && old.allows("minecraft:the_end")
                && !old.allows("minecraft:the_nether") && !old.allows("example:moon"),
                "dimension filters are independent");
        check(CacheSettings.DEFAULT.effective().radius() == 64, "balanced preset");
    }

    private static void multipleBases(Path root) throws Exception {
        String dim = "minecraft:overworld";
        String old = "a".repeat(64);
        String next = "b".repeat(64);
        Files.createDirectories(root.resolve(old));
        Files.writeString(root.resolve("bases.json"), """
                {"pins":{"minecraft:overworld":{"folder":"%s","blockX":0,"blockZ":0}}}
                """.formatted(old));
        var migrated = BasePins.bind(new CacheIdentity(root, root.resolve(next), QUAD_BYTES), dim).getFirst();
        check(migrated.radius() == CacheSettings.get().baseRadius() && migrated.previous().contains(old),
                "preserve legacy bases and original compatibility folder");
        var harbor = new BasePins.Pin(next, 800, 0, "Harbor", 3, java.util.List.of());
        BasePins.set(root, dim, java.util.List.of(migrated, harbor));
        var list = BasePins.load(root).get(dim);
        check(list.size() == 2 && list.getLast().equals(harbor), "per-base names and radii persisted");
        Path saved = Files.write(root.resolve(old).resolve("0_0_0.ntc"), new byte[5]);
        Path current = Files.createDirectories(root.resolve(next));
        Path protectedFile = Files.write(current.resolve("6_0_0.ntc"), new byte[12]);
        Files.write(current.resolve("9_0_0.ntc"), new byte[10]);
        check(CacheStorage.baseUsage(root, harbor).get(3, TimeUnit.SECONDS) == 12, "per-base disk usage");
        check(CacheStorage.trimTo(root, 0) == 17 && Files.exists(saved) && Files.exists(protectedFile),
                "protect multiple areas across identity changes");
        BasePins.set(root, dim, java.util.List.of(migrated));
        check(CacheStorage.trimTo(root, 0) == 5 && Files.exists(saved), "remove one base independently");
    }

    private static void incrementalPlanning() {
        var start = new CacheStorage.Area(0, 0, 0, 16, -4, 19, 5);
        var east = new CacheStorage.Area(3, 0, 0, 16, -4, 19, 5);
        check(!new Region(0, 0, 0).gainsCoverage(start, east), "interior not reread");
        check(new Region(2, 0, 0).gainsCoverage(start, east), "partially exposed edge is discovered");
        check(!new Region(-2, 0, 0).gainsCoverage(start, east), "receding edge is not reread");
        check(CacheSession.ring(3, 0, 500) < CacheSession.ring(4, 0, 1), "near ring precedes next ring");
        check(CacheSession.memoryBudget(2048, 2000, 200, 384) == 120, "reserve headroom for live builds");
        check(CacheSession.memoryBudget(2048, 500, 200, 384) == 384, "recover cache budget");
        check(CacheStorage.unchanged(mesh(3, 10), mesh(3, 10)) && !CacheStorage.unchanged(mesh(3, 10), mesh(3, 11)),
                "compare exact vertex content before compression");
    }

    private static void movingWater() throws Exception {
        long key = SectionPos.asLong(0, 0, 0);
        byte[] data = new byte[3 * QUAD_BYTES];
        var vertices = ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 4; i++) vertices.putShort(64 + i * 16, (short) (20 * 2048));
        var mesh = new Mesh(0, new int[]{1,0,0,0,0,0,0}, data, 2);
        var terrain = new FakeTerrain();
        terrain.installed.add(key);
        var order = new MovingTranslucency();
        order.track(key, mesh, 64);
        for (int side : new int[]{-32, 32}) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            int sent = 0;
            while (sent == 0 && System.nanoTime() < deadline) {
                sent = order.update(terrain, side, 8, 8, System.nanoTime(), 256);
                Thread.sleep(5);
            }
            check(sent == 128, "only translucent prefix uploaded after changing sides");
        }
        order.remove(key);
        check(order.update(terrain, -32, 8, 8, System.nanoTime(), 256) == 0, "live replacement cancels resort");
        order.close();
    }

    private static final class FakeTerrain implements TerrainAccess {
        private final HashSet<Long> installed = new HashSet<>();
        private CacheSession session;

        @Override
        public int ntc$quadBytes() { return QUAD_BYTES; }

        @Override
        public void ntc$bind(CacheSession session) { this.session = session; }

        @Override
        public boolean ntc$updateTranslucent(long key, byte[] prefix) { return installed.contains(key); }

        @Override
        public boolean ntc$restore(long key, Mesh mesh) { return installed.add(key); }

        @Override
        public void ntc$remove(long key) {
            installed.remove(key);
            session.removed(key);
        }
    }

    private static Mesh mesh(int quads, int seed) {
        byte[] vertices = new byte[quads * QUAD_BYTES];
        new Random(seed).nextBytes(vertices);
        return new Mesh(0x00f0f0f0, new int[]{quads, 0, 0, 0, 0, 0, 0}, vertices);
    }

    private static void equivalent(Mesh expected, Mesh actual) {
        check(actual != null && expected.bounds() == actual.bounds()
                && expected.translucent() == actual.translucent()
                && Arrays.equals(expected.counts(), actual.counts())
                && Arrays.equals(expected.vertices(), actual.vertices()), "mesh contents");
    }

    private static void check(boolean passed, String description) {
        if (!passed) throw new AssertionError(description);
    }
}
