package io.github.nvidiumterraincache;

public interface TerrainAccess {
    int ntc$quadBytes();
    void ntc$bind(CacheSession session);
    boolean ntc$restore(long key, Mesh mesh);
    boolean ntc$updateTranslucent(long key, byte[] prefix);
    void ntc$remove(long key);
}
