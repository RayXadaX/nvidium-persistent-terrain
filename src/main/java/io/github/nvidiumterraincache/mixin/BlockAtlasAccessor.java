package io.github.nvidiumterraincache.mixin;

import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;

@Mixin(TextureAtlas.class)
public interface BlockAtlasAccessor {
    @Accessor("texturesByName")
    Map<Identifier, TextureAtlasSprite> ntc$sprites();

    @Accessor("width")
    int ntc$width();

    @Accessor("height")
    int ntc$height();
}
