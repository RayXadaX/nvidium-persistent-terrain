package io.github.nvidiumterraincache.mixin;

import me.cortex.nvidium.util.BufferArena;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BufferArena.class, remap = false)
public interface ArenaAccessor {
    @Accessor("totalQuads")
    long ntc$totalQuads();

    @Accessor("totalQuads")
    void ntc$totalQuads(long value);
}
