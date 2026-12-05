package io.github.nvidiumterraincache;

import io.github.nvidiumterraincache.mixin.BlockAtlasAccessor;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

record CacheIdentity(Path root, Path directory, int quadBytes) {
    static BlockAtlasAccessor blockAtlas(Minecraft client) {
        return (BlockAtlasAccessor) client.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
    }

    static CacheIdentity create(Minecraft client, ClientLevel level, int quadBytes, BlockAtlasAccessor atlas) {
        var server = client.getSingleplayerServer();
        if (!client.isLocalServer() || server == null || atlas.ntc$sprites().isEmpty()) return null;
        Path root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()
                .resolve("nvidium-terrain-cache");
        String dimension = level.dimension().identifier().toString();
        MessageDigest hash = sha256();
        add(hash, "mesh-v1:" + dimension + ":" + quadBytes + ":"
                + atlas.ntc$width() + ":" + atlas.ntc$height());
        FabricLoader.getInstance().getAllMods().stream()
                .map(mod -> {
                    var metadata = mod.getMetadata();
                    // The v1 mesh layout is unchanged. Keep the identity of existing 0.1.0 caches.
                    return metadata.getId().equals("nvidium_terrain_cache") ? "nvidium_terrain_cache:0.1.0+mc26.3"
                            : metadata.getId() + ":" + metadata.getVersion().getFriendlyString();
                })
                .sorted().forEach(value -> add(hash, value));
        // This addon's resource pack only supplies translations for the settings page.
        client.getResourcePackRepository().getSelectedIds().stream()
                .filter(id -> !id.equals("nvidium_terrain_cache"))
                .forEach(id -> add(hash, id));
        atlas.ntc$sprites().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().toString()))
                .forEach(entry -> {
                    var sprite = entry.getValue();
                    add(hash, entry.getKey() + ":" + sprite.getU0() + ":" + sprite.getV0()
                            + ":" + sprite.getU1() + ":" + sprite.getV1());
                });
        return new CacheIdentity(root, root.resolve(HexFormat.of().formatHex(hash.digest())), quadBytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void add(MessageDigest hash, String value) {
        hash.update(value.getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
    }

    static long distanceSquared(long key, int x, int y, int z) {
        long dx = (long) SectionPos.x(key) - x;
        long dy = (long) SectionPos.y(key) - y;
        long dz = (long) SectionPos.z(key) - z;
        return dx * dx + dy * dy + dz * dz;
    }
}
