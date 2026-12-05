package io.github.nvidiumterraincache.mixin;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import me.cortex.nvidium.managers.RegionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RegionManager.class, remap = false)
public interface RegionManagerAccessor {
    @Accessor("regionTransformationIdMapping")
    Long2IntOpenHashMap ntc$transforms();
}
