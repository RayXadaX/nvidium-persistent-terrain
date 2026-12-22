package io.github.nvidiumterraincache;

import io.github.nvidiumterraincache.mixin.SodiumSections;
import io.github.nvidiumterraincache.mixin.SodiumWorld;
import me.cortex.nvidium.Nvidium;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import java.util.function.BiConsumer;

public final class RendererCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("Nvidium Terrain Cache");
    private final TerrainAccess terrain;
    private ClientLevel owner;
    private String dimension;
    private Object atlasLayout;
    private CacheSession session;
    private boolean disabled;

    public RendererCache(TerrainAccess terrain) {
        this.terrain = terrain;
    }

    public void bind() {
        if (disabled) return;
        if (!CacheSettings.get().enabled()) {
            close(true);
            atlasLayout = null;
            return;
        }
        var client = Minecraft.getInstance();
        ClientLevel level = client.level;
        if (owner != null && level != owner) {
            close(true);
            disabled = true;
            return;
        }
        if (level == null || !client.isLocalServer() || client.getSingleplayerServer() == null) return;
        if (owner == null) {
            owner = level;
            dimension = level.dimension().identifier().toString();
        }
        if (!CacheSettings.get().allows(dimension)) {
            close(true);
            atlasLayout = null;
            return;
        }
        try {
            var atlas = CacheIdentity.blockAtlas(client);
            if (atlas.ntc$sprites() == atlasLayout || atlas.ntc$sprites().isEmpty()) return;
            close(true);
            atlasLayout = atlas.ntc$sprites();
            var identity = CacheIdentity.create(client, level, terrain.ntc$quadBytes(), atlas);
            if (identity != null) {
                session = new CacheSession(identity, terrain, level.getMinSectionY(), level.getMaxSectionY());
                try {
                    session.pins = BasePins.bind(identity, dimension);
                } catch (java.io.IOException e) {
                    LOGGER.warn("Cannot read protected terrain settings", e);
                }
                CacheSession.active = session;
                terrain.ntc$bind(session);
            }
        } catch (RuntimeException exception) {
            LOGGER.warn("Nvidium terrain cache could not initialize for this renderer", exception);
            disabled = true;
        }
    }

    public boolean render(double x, double y, double z, int availableMiB, int usedMiB) {
        bind();
        if (session == null) return false;
        var sodium = (SodiumWorld) SodiumWorldRenderer.instance();
        if (sodium == null) return false;
        var sections = (SodiumSections) sodium.ntc$sections();
        if (sections == null) return false;
        var client = Minecraft.getInstance();
        var forward = client.gameRenderer.mainCamera().forwardVector();
        var view = CacheSettings.get().prioritizeView() ? new ViewPriority(forward.x(), forward.y(), forward.z())
                : ViewPriority.NONE;
        session.frameState(usedMiB, x, y, z);
        return session.render(SectionPos.posToSectionCoord(x), SectionPos.posToSectionCoord(y),
                SectionPos.posToSectionCoord(z), client.options.getEffectiveRenderDistance(),
                Nvidium.config.region_keep_distance, availableMiB, usedMiB + 128 < availableMiB, view, key -> {
                    var section = sections.ntc$section(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
                    return section != null && section.isBuilt();
                });
    }

    public void committed(long elapsedNs) {
        if (session != null) session.committed(elapsedNs);
    }

    public void debugInfo(BiConsumer<String, String> lines) {
        if (session != null) session.debugInfo(lines);
    }

    public void close(boolean removeProvisional) {
        if (session == null) return;
        session.close(removeProvisional);
        session = null;
        terrain.ntc$bind(null);
    }
}
