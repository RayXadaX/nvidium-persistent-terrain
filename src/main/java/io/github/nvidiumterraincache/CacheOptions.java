package io.github.nvidiumterraincache;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.structure.BooleanOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.IntegerOptionBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public final class CacheOptions implements ConfigEntryPoint, ClientModInitializer {
    private boolean enabled;
    private boolean adaptive;
    private boolean view;
    private boolean portal;
    private boolean stats;
    private boolean fastCompression;
    private int radius;
    private int vram;
    private int ram;
    private int disk;
    private int upload;

    @Override
    public void onInitializeClient() {
        CacheSettings.initialize();
    }

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        register(builder, CacheSettings.initialize());
    }

    void register(ConfigBuilder builder, CacheSettings value) {
        enabled = value.enabled();
        adaptive = value.adaptive();
        view = value.prioritizeView();
        portal = value.warmDimensions();
        stats = value.statistics();
        fastCompression = value.fastCompression();
        radius = value.radius();
        vram = value.vramMiB();
        ram = value.ramMiB();
        disk = value.diskMiB();
        upload = value.uploadKiB();
        var defaults = CacheSettings.DEFAULT;
        var page = builder.createOptionPage().setName(Component.translatable("ntc.options.page"));
        page.addOption(toggle(builder, "enabled", defaults.enabled(), v -> enabled = v, () -> enabled));
        page.addOption(toggle(builder, "view", defaults.prioritizeView(), v -> view = v, () -> view));
        page.addOption(toggle(builder, "adaptive", defaults.adaptive(), v -> adaptive = v, () -> adaptive));
        page.addOption(toggle(builder, "portal", defaults.warmDimensions(), v -> portal = v, () -> portal));
        page.addOption(slider(builder, "radius", 2, 128, 1, defaults.radius(), "",
                v -> radius = v, () -> radius));
        page.addOption(slider(builder, "vram", 16, 2048, 16, defaults.vramMiB(), " MiB",
                v -> vram = v, () -> vram));
        page.addOption(slider(builder, "ram", 32, 1024, 16, defaults.ramMiB(), " MiB",
                v -> ram = v, () -> ram));
        page.addOption(slider(builder, "disk", 128, 32768, 128, defaults.diskMiB(), " MiB",
                v -> disk = v, () -> disk));
        page.addOption(slider(builder, "upload", 128, 4096, 128, defaults.uploadKiB(), " KiB",
                v -> upload = v, () -> upload));
        page.addOption(toggle(builder, "stats", defaults.statistics(), v -> stats = v, () -> stats));
        page.addOption(toggle(builder, "compression", defaults.fastCompression(), v -> fastCompression = v,
                () -> fastCompression));
        builder.registerOwnModOptions()
                .setColorTheme(builder.createColorTheme().setBaseThemeRGB(0x79C8DA))
                .addPage(page);
    }

    private BooleanOptionBuilder toggle(ConfigBuilder builder,
            String key, boolean initial, Consumer<Boolean> set, Supplier<Boolean> get) {
        return builder.createBooleanOption(id(key))
                .setName(title(key)).setTooltip(help(key)).setDefaultValue(initial)
                .setBinding(set::accept, get::get).setStorageHandler(this::save);
    }

    private IntegerOptionBuilder slider(ConfigBuilder builder,
            String key, int min, int max, int step, int initial, String unit, IntConsumer set, IntSupplier get) {
        return builder.createIntegerOption(id(key))
                .setName(title(key)).setTooltip(help(key)).setDefaultValue(initial).setRange(min, max, step)
                .setValueFormatter(v -> Component.literal(v + unit))
                .setBinding(set::accept, get::getAsInt).setStorageHandler(this::save);
    }

    private static Identifier id(String key) {
        return Identifier.fromNamespaceAndPath("nvidium_terrain_cache", key);
    }

    private static Component title(String key) {
        return Component.translatable("ntc.options." + key);
    }

    private static Component help(String key) {
        return Component.translatable("ntc.options." + key + ".tooltip");
    }

    private void save() {
        CacheSettings.save(new CacheSettings(enabled, adaptive, view, portal, radius, vram, ram, disk, upload,
                stats, fastCompression));
    }
}
