package io.github.nvidiumterraincache;

import com.google.gson.Gson;
import net.minecraft.core.SectionPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class BasePins {
    record Pin(String folder, int blockX, int blockZ, String name, int radius, List<String> previous) {
        Pin {
            if (folder == null || !folder.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Unknown mesh folder");
            name = name == null || name.isBlank() ? "Base 1" : name.strip();
            radius = radius == 0 ? CacheSettings.get().baseRadius() : Math.clamp(radius, 1, 128);
            previous = previous == null ? List.of() : List.copyOf(previous);
        }

        Pin bind(String current) {
            if (folder.equals(current)) return this;
            var history = new java.util.ArrayList<>(previous);
            history.remove(current);
            history.add(folder);
            return new Pin(current, blockX, blockZ, name, radius, history);
        }

        private boolean inside(int x, int z) {
            long dx = (long) (blockX >> 4) - x;
            long dz = (long) (blockZ >> 4) - z;
            return dx * dx + dz * dz <= radius * radius;
        }

        boolean contains(long key) {
            return inside(SectionPos.x(key), SectionPos.z(key));
        }

        boolean intersects(Region region) {
            int x = region.x() * 8, z = region.z() * 8;
            return inside(Math.clamp(blockX >> 4, x, x + 7), Math.clamp(blockZ >> 4, z, z + 7));
        }

        boolean protects(Path file) {
            String dir = file.getParent().getFileName().toString();
            if (!folder.equals(dir) && !previous.contains(dir)) return false;
            Region region = Region.fromFilename(file.getFileName().toString());
            return region != null && intersects(region);
        }
    }

    private record Data(Map<String, Pin> pins, Map<String, List<Pin>> bases) {}
    private static final Gson JSON = new Gson();
    private static final String FILE = "bases.json";

    static synchronized Map<String, List<Pin>> load(Path root) throws IOException {
        Path path = root.resolve(FILE);
        if (Files.notExists(path)) return Map.of();
        try {
            Data data = JSON.fromJson(Files.readString(path), Data.class);
            var all = new HashMap<String, List<Pin>>();
            if (data.bases != null) data.bases.forEach((dim, list) -> all.put(dim, List.copyOf(list)));
            else data.pins.forEach((dim, pin) -> all.put(dim, List.of(pin)));
            return Map.copyOf(all);
        } catch (RuntimeException e) {
            throw new IOException("Invalid base settings. Skipping cache cleanup.", e);
        }
    }

    static synchronized void set(Path root, String dimension, List<Pin> pins) throws IOException {
        var all = new HashMap<>(load(root));
        if (pins.isEmpty()) all.remove(dimension);
        else all.put(dimension, List.copyOf(pins));
        Files.createDirectories(root);
        Path temp = Files.createTempFile(root, "bases-", ".tmp");
        try {
            Files.writeString(temp, JSON.toJson(new Data(null, all)));
            Files.move(temp, root.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static synchronized List<Pin> bind(CacheIdentity identity, String dimension) throws IOException {
        var old = load(identity.root()).getOrDefault(dimension, List.of());
        if (old.isEmpty()) return old;
        // Freeze the legacy shared radius before the user changes the default for new bases.
        boolean legacy = JSON.fromJson(Files.readString(identity.root().resolve(FILE)), Data.class).pins != null;
        String folder = identity.directory().getFileName().toString();
        var current = old.stream().map(pin -> pin.bind(folder)).toList();
        if (legacy || !current.equals(old)) set(identity.root(), dimension, current);
        return current;
    }

    static boolean protectedFile(Path file, Map<String, List<Pin>> pins) {
        for (var list : pins.values()) for (Pin pin : list) if (pin.protects(file)) return true;
        return false;
    }
}
