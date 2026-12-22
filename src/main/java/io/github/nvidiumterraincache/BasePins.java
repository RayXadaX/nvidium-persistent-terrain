package io.github.nvidiumterraincache;

import com.google.gson.Gson;
import net.minecraft.core.SectionPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

final class BasePins {
    record Pin(String folder, int blockX, int blockZ) {
        private long distance(int x, int z) {
            long dx = (long) (blockX >> 4) - x;
            long dz = (long) (blockZ >> 4) - z;
            return dx * dx + dz * dz;
        }

        boolean contains(long key, int radius) {
            return distance(SectionPos.x(key), SectionPos.z(key)) <= radius * radius;
        }

        boolean intersects(Region region, int radius) {
            int x = region.x() * 8, z = region.z() * 8;
            return distance(Math.clamp(blockX >> 4, x, x + 7),
                    Math.clamp(blockZ >> 4, z, z + 7)) <= radius * radius;
        }
    }

    private record Data(Map<String, Pin> pins) {}
    private static final Gson JSON = new Gson();
    private static final String FILE = "bases.json";

    static synchronized Map<String, Pin> load(Path root) throws IOException {
        Path path = root.resolve(FILE);
        if (Files.notExists(path)) return Map.of();
        try {
            return Map.copyOf(JSON.fromJson(Files.readString(path), Data.class).pins());
        } catch (RuntimeException e) {
            throw new IOException("Invalid base settings. Skipping cache cleanup.", e);
        }
    }

    static synchronized void set(Path root, String dimension, Pin pin) throws IOException {
        var pins = new HashMap<>(load(root));
        if (pin == null) pins.remove(dimension);
        else pins.put(dimension, pin);
        Files.createDirectories(root);
        Path temp = Files.createTempFile(root, "bases-", ".tmp");
        try {
            Files.writeString(temp, JSON.toJson(new Data(pins)));
            Files.move(temp, root.resolve(FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static synchronized Pin bind(CacheIdentity identity, String dimension) throws IOException {
        Pin pin = load(identity.root()).get(dimension);
        String folder = identity.directory().getFileName().toString();
        if (pin != null && !folder.equals(pin.folder())) {
            pin = new Pin(folder, pin.blockX(), pin.blockZ());
            set(identity.root(), dimension, pin);
        }
        return pin;
    }

    static boolean protectedFile(Path file, Map<String, Pin> pins, int radius) {
        Region region = Region.fromFilename(file.getFileName().toString());
        String folder = file.getParent().getFileName().toString();
        for (Pin pin : pins.values()) {
            if (folder.equals(pin.folder()) && region != null && pin.intersects(region, radius)) return true;
        }
        return false;
    }
}
