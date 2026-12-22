package io.github.nvidiumterraincache;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.structure.BooleanOptionBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.api.config.structure.IntegerOptionBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import io.github.nvidiumterraincache.CacheSettings.Profile;
import java.util.Locale;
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
    private Profile profile;
    private int baseRadius;
    private boolean overworld, nether, end, other;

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
        profile = value.profile();
        baseRadius = value.baseRadius();
        overworld = value.overworld();
        nether = value.nether();
        end = value.end();
        other = value.other();
        var defaults = CacheSettings.DEFAULT;
        var page = builder.createOptionPage().setName(Component.translatable("ntc.options.page"));
        page.addOption(toggle(builder, "enabled", defaults.enabled(), v -> enabled = v, () -> enabled));
        page.addOption(builder.createEnumOption(id("profile"), Profile.class)
                .setName(title("profile")).setTooltip(help("profile")).setImpact(OptionImpact.VARIES)
                .setElementNameProvider(p -> title("profile." + p.name().toLowerCase(Locale.ROOT)))
                .setDefaultValue(defaults.profile()).setBinding(p -> profile = p, () -> profile)
                .setStorageHandler(this::save));
        page.addOption(toggle(builder, "view", defaults.prioritizeView(), v -> view = v, () -> view));
        page.addOption(toggle(builder, "portal", defaults.warmDimensions(), v -> portal = v, () -> portal));
        page.addOptionGroup(builder.createOptionGroup().setName(title("base"))
                .addOption(builder.createExternalButtonOption(id("manage"))
                        .setName(title("manage")).setTooltip(help("manage"))
                        .setScreenConsumer(parent -> Minecraft.getInstance().gui.setScreen(new BaseScreen(parent))))
                .addOption(slider(builder, "base_radius", 1, 128, 1, defaults.baseRadius(), "",
                        v -> baseRadius = v, () -> baseRadius)));
        page.addOptionGroup(builder.createOptionGroup().setName(title("dimensions"))
                .addOption(toggle(builder, "overworld", true, v -> overworld = v, () -> overworld))
                .addOption(toggle(builder, "nether", true, v -> nether = v, () -> nether))
                .addOption(toggle(builder, "end", true, v -> end = v, () -> end))
                .addOption(toggle(builder, "other", true, v -> other = v, () -> other)));

        var advanced = builder.createOptionPage().setName(title("advanced"));
        var custom = builder.createOptionGroup().setName(title("custom"));
        custom.addOption(toggle(builder, "adaptive", defaults.adaptive(), v -> adaptive = v, () -> adaptive)
                .setControlHiddenWhenDisabled(true)
                .setEnabledProvider(s -> s.readEnumOption(id("profile"), Profile.class) == Profile.CUSTOM, id("profile")));
        custom.addOption(slider(builder, "radius", 2, 128, 1, defaults.radius(), "",
                v -> radius = v, () -> radius));
        custom.addOption(slider(builder, "vram", 16, 2048, 16, defaults.vramMiB(), " MiB",
                v -> vram = v, () -> vram));
        custom.addOption(slider(builder, "ram", 32, 1024, 16, defaults.ramMiB(), " MiB",
                v -> ram = v, () -> ram));
        advanced.addOption(slider(builder, "disk", 128, 32768, 128, defaults.diskMiB(), " MiB",
                v -> disk = v, () -> disk));
        custom.addOption(slider(builder, "upload", 128, 4096, 128, defaults.uploadKiB(), " KiB",
                v -> upload = v, () -> upload));
        advanced.addOptionGroup(custom);
        advanced.addOption(toggle(builder, "stats", defaults.statistics(), v -> stats = v, () -> stats));
        advanced.addOption(toggle(builder, "compression", defaults.fastCompression(), v -> fastCompression = v,
                () -> fastCompression));
        builder.registerOwnModOptions()
                .setColorTheme(builder.createColorTheme().setBaseThemeRGB(0x79C8DA))
                .addPage(page).addPage(advanced);
    }

    private BooleanOptionBuilder toggle(ConfigBuilder builder,
            String key, boolean initial, Consumer<Boolean> set, Supplier<Boolean> get) {
        return builder.createBooleanOption(id(key))
                .setName(title(key)).setTooltip(help(key)).setImpact(impact(key)).setDefaultValue(initial)
                .setBinding(set::accept, get::get).setStorageHandler(this::save);
    }

    private IntegerOptionBuilder slider(ConfigBuilder builder,
            String key, int min, int max, int step, int initial, String unit, IntConsumer set, IntSupplier get) {
        var option = builder.createIntegerOption(id(key))
                .setName(title(key)).setTooltip(help(key)).setImpact(impact(key)).setDefaultValue(initial).setRange(min, max, step)
                .setValueFormatter(v -> format(key, v, unit))
                .setBinding(set::accept, get::getAsInt).setStorageHandler(this::save);
        if (!key.equals("disk") && !key.equals("base_radius")) {
            option.setControlHiddenWhenDisabled(true);
            option.setEnabledProvider(s -> s.readEnumOption(id("profile"), Profile.class) == Profile.CUSTOM, id("profile"));
        }
        return option;
    }

    private static Component format(String key, int v, String unit) {
        if (unit.isEmpty()) return Component.translatable("ntc.options.chunks", v);
        if (key.equals("upload")) {
            String speed = v <= 256 ? "slow" : v <= 512 ? "moderate" : v <= 1024 ? "normal" :
                    v <= 2048 ? "fast" : "max";
            return Component.translatable("ntc.options." + speed).append(" (" + v + " KiB)");
        }
        return Component.literal(v % 1024 == 0 ? v / 1024 + " GiB" : v + unit);
    }

    private static OptionImpact impact(String key) {
        return switch (key) {
            case "enabled", "overworld", "nether", "end", "other" -> OptionImpact.VARIES;
            case "radius", "vram", "upload" -> OptionImpact.HIGH;
            case "adaptive", "ram", "compression", "base_radius" -> OptionImpact.MEDIUM;
            default -> OptionImpact.LOW;
        };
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
                stats, fastCompression, profile, baseRadius, overworld, nether, end, other));
    }
}
