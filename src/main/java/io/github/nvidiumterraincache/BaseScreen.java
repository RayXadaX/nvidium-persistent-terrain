package io.github.nvidiumterraincache;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.LoggerFactory;

import java.io.IOException;

final class BaseScreen extends Screen {
    private final Screen parent;
    private final CacheSession session = CacheSession.active;
    private StringWidget status;

    BaseScreen(Screen parent) {
        super(text("manage"));
        this.parent = parent;
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("ntc.options." + key, args);
    }

    private StringWidget line(int y, Component message) {
        return addRenderableWidget(new StringWidget(4, y, width - 8, 12, message, font));
    }

    private void button(int y, String name, Runnable action) {
        addRenderableWidget(Button.builder(text(name), b -> action.run())
                .bounds(width / 2 - 122, y, 244, 20).build());
    }

    private boolean available() {
        return session != null && session == CacheSession.active && minecraft.player != null
                && minecraft.level != null && minecraft.getSingleplayerServer() != null;
    }

    @Override
    protected void init() {
        int y = Math.max(3, (height - 200) / 2);
        line(y, title);
        button(y + 178, "back", this::onClose);
        if (!available()) {
            line(y + 55, text("unavailable"));
            line(y + 72, text("enableHint"));
            return;
        }
        var settings = CacheSettings.get();
        var pin = session.pin;
        line(y + 17, Component.literal(minecraft.level.dimension().identifier().toString()));
        line(y + 31, pin == null ? text("unset") : text("center", pin.blockX(), pin.blockZ(), settings.baseRadius()));
        line(y + 45, text("usage", session.restoredCount(), session.usedMiB(), session.limitMiB));
        line(y + 59, text("distance", session.radius(), settings.radius()));
        status = line(y + 73, text("reading"));
        disk(false);
        button(y + 91, pin == null ? "set" : "move", () -> change(true));
        if (pin != null) button(y + 113, "remove", () -> change(false));
        button(y + 140, "clear", () -> minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            minecraft.gui.setScreen(this);
            if (yes && available()) disk(true);
        }, text("clear"), text("confirm"))));
    }

    private int request;

    private void disk(boolean clear) {
        int token = ++request;
        CacheStorage.diskUsage(session.identity.root(), clear).whenComplete((bytes, error) ->
                minecraft.execute(() -> {
                    if (request != token || !available()) return;
                    if (error != null) failure(error);
                    else status.setMessage(text("diskUse", bytes >> 20, CacheSettings.get().diskMiB()));
                }));
    }

    private void change(boolean set) {
        if (!available()) return;
        var id = session.identity;
        var pos = minecraft.player.blockPosition();
        var pin = set ? new BasePins.Pin(id.directory().getFileName().toString(), pos.getX(), pos.getZ()) : null;
        try {
            BasePins.set(id.root(), minecraft.level.dimension().identifier().toString(), pin);
            session.pin = pin;
            CacheStorage.flushSoon();
            minecraft.gui.setScreen(new BaseScreen(parent));
        } catch (IOException e) {
            request++;
            failure(e);
        }
    }

    private void failure(Throwable e) {
        status.setMessage(text("error"));
        LoggerFactory.getLogger("Nvidium Terrain Cache").warn("Cache management failed", e);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
