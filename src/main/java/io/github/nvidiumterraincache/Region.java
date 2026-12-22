package io.github.nvidiumterraincache;

import net.minecraft.core.SectionPos;

record Region(int x, int y, int z) {
    private static final java.util.regex.Pattern FILENAME =
            java.util.regex.Pattern.compile("(-?\\d+)_(-?\\d+)_(-?\\d+)\\.ntc");

    static Region of(int x, int y, int z) {
        return new Region(x >> 3, y >> 2, z >> 3);
    }

    static Region of(long section) {
        return of(SectionPos.x(section), SectionPos.y(section), SectionPos.z(section));
    }

    int slot(long section) {
        return (SectionPos.x(section) & 7) | ((SectionPos.z(section) & 7) << 3)
                | ((SectionPos.y(section) & 3) << 6);
    }

    long key(int slot) {
        return SectionPos.asLong(x * 8 + (slot & 7), y * 4 + (slot >> 6), z * 8 + ((slot >> 3) & 7));
    }

    String filename() {
        return x + "_" + y + "_" + z + ".ntc";
    }

    static Region fromFilename(String name) {
        var matcher = FILENAME.matcher(name);
        if (!matcher.matches()) return null;
        try {
            return new Region(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(3)));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    boolean intersects(CacheStorage.Area area) {
        return (long) x * 8 <= area.x() + area.radius() && (long) x * 8 + 7 >= area.x() - area.radius()
                && (long) z * 8 <= area.z() + area.radius() && (long) z * 8 + 7 >= area.z() - area.radius()
                && (long) y * 4 <= area.maxY() && (long) y * 4 + 3 >= area.minY();
    }

    boolean gainsCoverage(CacheStorage.Area old, CacheStorage.Area next) {
        if (!intersects(next)) return false;
        if (old == null) return true;
        return Math.max(x * 8, next.x() - next.radius()) < old.x() - old.radius()
                || Math.min(x * 8 + 7, next.x() + next.radius()) > old.x() + old.radius()
                || Math.max(z * 8, next.z() - next.radius()) < old.z() - old.radius()
                || Math.min(z * 8 + 7, next.z() + next.radius()) > old.z() + old.radius();
    }

    long distanceSquared(int cameraX, int cameraY, int cameraZ) {
        long nearest = SectionPos.asLong(Math.clamp(cameraX, x * 8, x * 8 + 7),
                Math.clamp(cameraY, y * 4, y * 4 + 3), Math.clamp(cameraZ, z * 8, z * 8 + 7));
        return CacheIdentity.distanceSquared(nearest, cameraX, cameraY, cameraZ);
    }
}
