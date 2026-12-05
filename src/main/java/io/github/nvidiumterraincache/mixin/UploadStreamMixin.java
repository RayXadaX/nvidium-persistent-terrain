package io.github.nvidiumterraincache.mixin;

import io.github.nvidiumterraincache.AdjacentCopies;
import io.github.nvidiumterraincache.CacheUploadAccess;
import me.cortex.nvidium.util.UploadingBufferStream;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = UploadingBufferStream.class, remap = false)
public abstract class UploadStreamMixin implements CacheUploadAccess {
    @Shadow public abstract void commit();
    @Unique private static final AdjacentCopies.Copy ntc$copy = ARBDirectStateAccess::glCopyNamedBufferSubData;
    @Unique private final AdjacentCopies ntc$copies = new AdjacentCopies();
    @Unique private boolean ntc$batching;

    @Override
    public void ntc$commitCachedUploads() {
        ntc$batching = true;
        try {
            commit();
        } finally {
            ntc$batching = false;
            ntc$copies.clear();
        }
    }

    @Redirect(method = "commit", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/ARBDirectStateAccess;glCopyNamedBufferSubData(IIJJJ)V"))
    private void ntc$copy(int source, int target, long from, long to, long bytes) {
        if (ntc$batching) {
            ntc$copies.enqueue(source, target, from, to, bytes, ntc$copy);
        } else {
            ntc$copy.issue(source, target, from, to, bytes);
        }
    }

    @Inject(method = "commit", at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL42;glMemoryBarrier(I)V", ordinal = 1))
    private void ntc$flushCopies(CallbackInfo callback) {
        if (ntc$batching) ntc$copies.flush();
    }
}
