package io.github.nvidiumterraincache;

public interface TerrainAccess {
    int ntc$quadBytes();
    void ntc$bind(CacheSession session);
    boolean ntc$restore(long key, Mesh mesh);
    void ntc$remove(long key);
}
