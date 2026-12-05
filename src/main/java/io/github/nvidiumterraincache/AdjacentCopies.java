package io.github.nvidiumterraincache;

/** Combines only consecutive, equivalent copies between two distinct buffers. */
public final class AdjacentCopies {
    @FunctionalInterface
    public interface Copy {
        void issue(int source, int target, long from, long to, long bytes);
    }

    private int source;
    private int target;
    private long from;
    private long to;
    private long bytes;
    private Copy pending;

    public void enqueue(int source, int target, long from, long to, long bytes, Copy copy) {
        if (pending != null && source != target && this.source == source && this.target == target
                && pending == copy && this.from + this.bytes == from && this.to + this.bytes == to) {
            this.bytes += bytes;
            return;
        }
        flush();
        this.source = source;
        this.target = target;
        this.from = from;
        this.to = to;
        this.bytes = bytes;
        pending = copy;
    }

    public void flush() {
        Copy copy = pending;
        pending = null;
        if (copy != null) copy.issue(source, target, from, to, bytes);
    }

    public void clear() {
        pending = null;
    }
}
