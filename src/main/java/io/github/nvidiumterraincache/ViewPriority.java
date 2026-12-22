package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;

record ViewPriority(double x, double y, double z) {
    static final ViewPriority NONE = new ViewPriority(0, 0, 0);

    boolean turnedFrom(ViewPriority previous) {
        if (this.equals(NONE) || previous.equals(NONE)) return !this.equals(previous);
        return x * previous.x + y * previous.y + z * previous.z < 0.89;
    }

    double penalty(long key, CacheStorage.Area area) {
        if (this.equals(NONE)) return 0;
        int dx = SectionPos.x(key) - area.x();
        int dy = SectionPos.y(key) - area.y();
        int dz = SectionPos.z(key) - area.z();
        double squared = (double) dx * dx + (double) dy * dy + (double) dz * dz;
        if (squared <= 16) return 0;
        double dot = x * dx + y * dy + z * dz;
        // A broad cone allows for the horizontal FOV and for sections near its edge.
        return dot > 0 && dot * dot >= squared * 0.30 ? 0 : area.radius() * (double) area.radius() * 1.5;
    }

    // Limit the camera advantage to similar distances, independent of cache radius.
    private double uploadScore(long distanceSquared, long key, CacheStorage.Area area) {
        return penalty(key, area) == 0 ? distanceSquared : distanceSquared * 1.25;
    }

    double score(long key, CacheStorage.Area area) {
        return uploadScore(area.priority(key), key, area);
    }

    double score(Region region, CacheStorage.Area area) {
        return uploadScore(area.priority(region), region.key(1 << 6 | 4 << 3 | 4), area);
    }
}
