package io.github.nvidiumterraincache.mixin;

import io.github.nvidiumterraincache.CacheSession;
import io.github.nvidiumterraincache.Mesh;
import io.github.nvidiumterraincache.TerrainAccess;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.nvidium.managers.RegionManager;
import me.cortex.nvidium.managers.SectionManager;
import me.cortex.nvidium.sodiumCompat.IRepackagedResult;
import me.cortex.nvidium.util.BufferArena;
import me.cortex.nvidium.util.SegmentedManager;
import me.cortex.nvidium.util.UploadingBufferStream;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.minecraft.core.SectionPos;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = SectionManager.class, remap = false)
public abstract class SectionManagerMixin implements TerrainAccess {
    @Shadow @Final private Long2IntOpenHashMap section2id;
    @Shadow @Final private Long2IntOpenHashMap section2terrain;
    @Shadow @Final private LongSet hiddenSectionKeys;
    @Shadow @Final private int quadVertexSize;
    @Shadow @Final public BufferArena terrainAreana;
    @Shadow @Final public UploadingBufferStream uploadStream;
    @Shadow @Final private RegionManager regionManager;
    @Unique private CacheSession ntc$session;

    @Override
    public int ntc$quadBytes() {
        return 4 * quadVertexSize;
    }

    @Override
    public void ntc$bind(CacheSession session) {
        ntc$session = session;
    }

    @Inject(method = "uploadChunkBuildResult", at = @At("HEAD"))
    private void ntc$acceptBuild(ChunkBuildOutput result, CallbackInfo callback) {
        if (ntc$session != null) ntc$session.realBuild(ntc$key(result));
    }

    @Inject(method = "uploadChunkBuildResult", at = @At("RETURN"))
    private void ntc$capture(ChunkBuildOutput result, CallbackInfo callback) {
        if (ntc$session == null) return;
        long key = ntc$key(result);
        var output = ((IRepackagedResult) result).getOutput();
        if (output == null || output.quads() == 0) {
            ntc$session.record(key, null);
            return;
        }
        if (!section2terrain.containsKey(key)) return;
        if (!ntc$ordinaryRegion(key)) {
            ntc$session.record(key, null);
            return;
        }

        // Keep the entire vertex stream, including sections made exclusively of water.
        int translucent = output.offsets()[7];
        if (translucent < 0 || translucent > output.quads()) return;
        int quads = output.quads();
        long length = (long) quads * ntc$quadBytes();
        if (length > Mesh.MAX_BYTES) {
            ntc$session.record(key, null);
            return;
        }
        int[] counts = new int[7];
        int sum = translucent;
        for (int i = 0; i < counts.length; i++) {
            counts[i] = output.offsets()[i] & 0xffff;
            sum += counts[i];
        }
        if (quads != sum) {
            ntc$session.record(key, null);
            return;
        }
        var min = output.min();
        var size = output.size();
        int bounds = (size.x << 4 | min.x) | ((size.y << 4 | min.y) << 8)
                | ((size.z << 4 | min.z) << 16);
        byte[] geometry = new byte[(int) length];
        output.geometry().getDirectBuffer().get(0, geometry);
        ntc$session.record(key, new Mesh(bounds, counts, geometry, translucent));
    }

    @Unique
    private static long ntc$key(ChunkBuildOutput result) {
        var section = result.section;
        return SectionPos.asLong(section.getChunkX(), section.getChunkY(), section.getChunkZ());
    }

    @Unique
    private boolean ntc$ordinaryRegion(long key) {
        long region = SectionPos.asLong(SectionPos.x(key) >> 3, SectionPos.y(key) >> 2, SectionPos.z(key) >> 3);
        return !hiddenSectionKeys.contains(key) && ((RegionManagerAccessor) regionManager).ntc$transforms().get(region) == 0;
    }

    @Override
    public boolean ntc$restore(long key, Mesh mesh) {
        if (section2id.containsKey(key) || !ntc$ordinaryRegion(key)
                || regionManager.regionCount() >= regionManager.maxRegions() - 128) return false;

        int address = terrainAreana.allocQuads(mesh.quads());
        if (address == SegmentedManager.SIZE_LIMIT) {
            // The pinned allocator increments its counter before attempting allocation.
            var arena = (ArenaAccessor) terrainAreana;
            arena.ntc$totalQuads(arena.ntc$totalQuads() - mesh.quads());
            return false;
        }

        int x = SectionPos.x(key);
        int y = SectionPos.y(key);
        int z = SectionPos.z(key);
        int id = -1;
        boolean installed = false;
        try {
            id = regionManager.allocateSection(x, y, z);
            long upload = terrainAreana.upload(uploadStream, address);
            MemoryUtil.memByteBuffer(upload, mesh.vertices().length).put(mesh.vertices());

            // Section metadata layout used by Nvidium 0.4.5.
            long metadata = regionManager.setSectionData(id);
            MemoryUtil.memPutInt(metadata, (x << 8) | (mesh.bounds() & 0xff));
            MemoryUtil.memPutInt(metadata + 4, ((y & 0x1ff) << 8) | ((mesh.bounds() >>> 8) & 0xff)
                    | (regionManager.getSectionRefId(id) << 18));
            MemoryUtil.memPutInt(metadata + 8, (z << 8) | ((mesh.bounds() >>> 16) & 0xff));
            MemoryUtil.memPutInt(metadata + 12, address);
            for (int i = 0; i < 7; i++) {
                MemoryUtil.memPutShort(metadata + 16 + i * 2L, (short) mesh.counts()[i]);
            }
            MemoryUtil.memPutShort(metadata + 30, (short) mesh.translucent());
            MemoryUtil.memPutInt(metadata + 32, mesh.translucent());
            // -1 selects Nvidium's sequential fallback. Live Sodium indices belong to a different build.
            MemoryUtil.memPutInt(metadata + 36, -1);
            MemoryUtil.memPutInt(metadata + 40, -1);
            MemoryUtil.memPutInt(metadata + 44, -1);
            section2id.put(key, id);
            section2terrain.put(key, address);
            installed = true;
            return true;
        } finally {
            if (!installed) {
                if (id != -1) regionManager.removeSection(id);
                terrainAreana.free(address);
            }
        }
    }

    @Override
    public boolean ntc$updateTranslucent(long key, byte[] prefix) {
        if (ntc$session == null || !ntc$session.isProvisional(key) || !section2terrain.containsKey(key)
                || !ntc$ordinaryRegion(key)) return false;
        long offset = Integer.toUnsignedLong(section2terrain.get(key)) * ntc$quadBytes();
        long upload = uploadStream.upload(terrainAreana.buffer, offset, prefix.length);
        MemoryUtil.memByteBuffer(upload, prefix.length).put(prefix);
        return true;
    }

    @Override
    @Invoker("deleteSection")
    public abstract void ntc$remove(long key);

    @Inject(method = "deleteSection(J)V", at = @At("RETURN"))
    private void ntc$removed(long key, CallbackInfo callback) {
        if (ntc$session != null) ntc$session.removed(key);
    }
}
