package io.github.nvidiumterraincache.mixin;

import com.mojang.renderpearl.frontend.FrontendRenderPass;
import io.github.nvidiumterraincache.CacheUploadAccess;
import io.github.nvidiumterraincache.RendererCache;
import io.github.nvidiumterraincache.TerrainAccess;
import me.cortex.nvidium.NvidiumWorldRenderer;
import me.cortex.nvidium.managers.SectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.BuilderTaskOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;


import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.minecraft.client.gui.components.debug.DebugFact;

@Mixin(value = NvidiumWorldRenderer.class, remap = false)
public abstract class RendererMixin {
    @Shadow @Final private SectionManager sectionManager;
    @Shadow public abstract int getMaxGeometryMemory();
    @Unique private RendererCache ntc$cache;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void ntc$init(CallbackInfo callback) {
        ntc$cache = new RendererCache((TerrainAccess) sectionManager);
    }

    @Inject(method = "uploadBuildResult", at = @At("HEAD"))
    private void ntc$beforeBuild(BuilderTaskOutput result, CallbackInfo callback) {
        ntc$cache.bind();
    }

    @Inject(method = "renderFrame", at = @At("HEAD"))
    private void ntc$beforeRender(TerrainRenderPass pass, FrontendRenderPass renderPass, Viewport viewport, FogParameters fog,
                                  ChunkRenderMatrices matrices, double x, double y, double z,
                                  CallbackInfo callback) {
        // Leave headroom for Sodium's normal uploads and Nvidium's own eviction threshold.
        boolean room = sectionManager.terrainAreana.getUsedMB() + 128 < getMaxGeometryMemory();
        if (ntc$cache.render(x, y, z, getMaxGeometryMemory(), room)) {
            // Nvidium can skip its normal commit when the view contains no visible regions.
            long start = System.nanoTime();
            sectionManager.commitChanges();
            ((CacheUploadAccess) sectionManager.uploadStream).ntc$commitCachedUploads();
            ntc$cache.committed(System.nanoTime() - start);
        }
    }

    @Inject(method = "addDebugInfo", at = @At("TAIL"))
    private void ntc$debug(BiConsumer<String, Consumer<DebugFact>> addFact, CallbackInfo callback) {
        ntc$cache.debugInfo((name, value) -> addFact.accept(name, fact -> fact.value(value)));
    }

    @Inject(method = "delete", at = @At("HEAD"))
    private void ntc$close(CallbackInfo callback) {
        ntc$cache.close(false);
    }
}
