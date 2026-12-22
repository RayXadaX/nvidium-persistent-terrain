package io.github.nvidiumterraincache;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public record CacheSettings(boolean enabled, boolean adaptive, boolean prioritizeView, boolean warmDimensions,
                            int radius, int vramMiB, int ramMiB, int diskMiB, int uploadKiB, boolean statistics,
                            boolean fastCompression, Profile profile, int baseRadius,
                            boolean overworld, boolean nether, boolean end, boolean other) {
    public enum Profile {
        AUTO, MINIMAL, PERFORMANCE, BALANCED, QUALITY, EXTREME, CUSTOM
    }

    boolean allows(String dimension) {
        return enabled && switch (dimension) {
            case "minecraft:overworld" -> overworld;
            case "minecraft:the_nether" -> nether;
            case "minecraft:the_end" -> end;
            default -> other;
        };
    }

    CacheSettings effective() {
        Profile chosen = profile;
        if (chosen == Profile.AUTO) {
            long heap = Runtime.getRuntime().maxMemory() >> 20;
            int cores = Runtime.getRuntime().availableProcessors();
            chosen = heap < 2048 || cores < 4 ? Profile.MINIMAL :
                    heap < 4096 || cores < 8 ? Profile.PERFORMANCE :
                    heap < 8192 ? Profile.BALANCED : Profile.QUALITY;
        }
        return switch (chosen) {
            case MINIMAL -> preset(16, 128, 64, 256);
            case PERFORMANCE -> preset(32, 256, 96, 512);
            case BALANCED -> preset(64, 384, 144, 1024);
            case QUALITY -> preset(96, 768, 256, 2048);
            case EXTREME -> preset(128, 1536, 512, 4096);
            default -> this;
        };
    }

    private CacheSettings preset(int distance, int gpu, int memory, int speed) {
        return new CacheSettings(enabled, true, prioritizeView, warmDimensions, distance, gpu, memory,
                diskMiB, speed, statistics, fastCompression, profile, baseRadius, overworld, nether, end, other);
    }

    public static final CacheSettings DEFAULT = new CacheSettings(true, true, true, true,
            128, 384, 144, 1024, 1024, false, false, Profile.BALANCED, 16, true, true, true, true);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile CacheSettings current = DEFAULT;
    private static volatile CacheSettings effective = DEFAULT.effective();
    private static boolean initialized;

    public static CacheSettings get() {
        return effective;
    }

    static synchronized CacheSettings initialize() {
        if (initialized) return current;
        initialized = true;
        Path file = file();
        if (Files.isRegularFile(file)) {
            try {
                current = read(file);
                effective = current.effective();
            } catch (IOException | RuntimeException exception) {
                LoggerFactory.getLogger("Nvidium Terrain Cache").warn("Could not read terrain cache settings", exception);
            }
        }
        return current;
    }

    static void save(CacheSettings draft) {
        CacheSettings value = draft.validated();
        if (current.equals(value)) return;
        try {
            write(file(), value);
            current = value;
            effective = value.effective();
            CacheStorage.applySettings();
        } catch (IOException exception) {
            LoggerFactory.getLogger("Nvidium Terrain Cache").warn("Could not save terrain cache settings", exception);
        }
    }

    static CacheSettings read(Path file) throws IOException {
        var defaults = GSON.toJsonTree(DEFAULT).getAsJsonObject();
        // Older configurations keep their exact slider values.
        defaults.addProperty("profile", "CUSTOM");
        GSON.fromJson(Files.readString(file), com.google.gson.JsonObject.class)
                .entrySet().forEach(entry -> defaults.add(entry.getKey(), entry.getValue()));
        return GSON.fromJson(defaults, CacheSettings.class).validated();
    }

    static void write(Path file, CacheSettings value) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectories(file.getParent());
        Files.writeString(temporary, GSON.toJson(value.validated()));
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("nvidium-terrain-cache.json");
    }

    CacheSettings validated() {
        return new CacheSettings(enabled, adaptive, prioritizeView, warmDimensions, Math.clamp(radius, 2, 128),
                Math.clamp(vramMiB, 16, 2048), Math.clamp(ramMiB, 32, 1024),
                Math.clamp(diskMiB, 128, 32768), Math.clamp(uploadKiB, 128, 4096), statistics, fastCompression,
                profile == null ? Profile.CUSTOM : profile, Math.clamp(baseRadius, 1, 128),
                overworld, nether, end, other);
    }
}
