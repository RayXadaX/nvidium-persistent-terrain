package io.github.nvidiumterraincache;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class BaseScreen extends Screen {
    private static final int PAGE = 3;
    private final Screen parent;
    private final CacheSession session = CacheSession.active;
    private StringWidget status;
    private int first, request;
    private int editing = -1;
    private EditBox name, radius;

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

    private Button button(int x, int y, int w, Component label, Runnable action) {
        return addRenderableWidget(Button.builder(label, b -> action.run())
                .bounds(width / 2 + x, y, w, 20).build());
    }

    private boolean available() {
        return session != null && session == CacheSession.active && minecraft.player != null
                && minecraft.level != null && minecraft.getSingleplayerServer() != null;
    }

    @Override
    protected void init() {
        request++;
        int y = Math.max(2, (height - 224) / 2);
        line(y, title);
        button(-140, y + 202, 280, text("back"), this::onClose);
        if (!available()) {
            line(y + 55, text("unavailable"));
            line(y + 72, text("enableHint"));
            return;
        }
        line(y + 14, Component.literal(minecraft.level.dimension().identifier().toString()));
        if (editing >= 0) {
            editor(y);
            return;
        }
        var pins = session.pins;
        first = Math.min(first, Math.max(0, (pins.size() - 1) / PAGE * PAGE));
        line(y + 28, text("usage", session.restoredCount(), session.usedMiB(), session.limitMiB));
        line(y + 41, text("distance", session.radius(), CacheSettings.get().radius()));
        status = line(y + 54, text("reading"));
        if (pins.isEmpty()) line(y + 94, text("unset"));
        for (int i = first; i < Math.min(first + PAGE, pins.size()); i++) {
            int index = i;
            var pin = pins.get(i);
            button(-140, y + 70 + (i - first) * 22, 280,
                    text("baseRow", font.plainSubstrByWidth(pin.name(), 88), pin.blockX(), pin.blockZ(), pin.radius()),
                    () -> edit(index));
        }
        button(-140, y + 137, 30, Component.literal("<"), () -> { first -= PAGE; rebuildWidgets(); }).active = first > 0;
        button(-106, y + 137, 212, text("addBase"), () -> edit(pins.size()));
        button(110, y + 137, 30, Component.literal(">"), () -> { first += PAGE; rebuildWidgets(); }).active = first + PAGE < pins.size();
        button(-140, y + 172, 280, text("clear"), () -> minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            minecraft.gui.setScreen(this);
            if (yes && available()) disk(true);
        }, text("clear"), text("confirm"))));
        disk(false);
    }

    private void edit(int index) {
        editing = index;
        rebuildWidgets();
    }

    private void editor(int y) {
        var pin = editing < session.pins.size() ? session.pins.get(editing) : null;
        var pos = minecraft.player.blockPosition();
        line(y + 30, text("center", pin == null ? pos.getX() : pin.blockX(),
                pin == null ? pos.getZ() : pin.blockZ(), pin == null ? CacheSettings.get().baseRadius() : pin.radius()));
        line(y + 47, text("fields"));
        name = addRenderableWidget(new EditBox(font, width / 2 - 138, y + 63, 210, 18, text("name")));
        name.setMaxLength(32);
        name.setValue(pin == null ? "Base " + (editing + 1) : pin.name());
        radius = addRenderableWidget(new EditBox(font, width / 2 + 80, y + 63, 58, 18, text("base_radius")));
        radius.setMaxLength(3);
        radius.setValue(Integer.toString(pin == null ? CacheSettings.get().baseRadius() : pin.radius()));
        status = line(y + 90, pin == null ? text("newHint") : text("reading"));
        button(-140, y + 110, 280, text(pin == null ? "set" : "saveBase"), () -> save(pin, false));
        if (pin != null) {
            button(-140, y + 133, 280, text("move"), () -> save(pin, true));
            button(-140, y + 156, 280, text("remove"), () -> minecraft.gui.setScreen(new ConfirmScreen(yes -> {
                minecraft.gui.setScreen(this);
                if (yes && available()) change(null);
            }, text("remove"), text("removeConfirm", pin.name()))));
            int token = request;
            CacheStorage.baseUsage(session.identity.root(), pin).whenComplete((bytes, error) ->
                    minecraft.execute(() -> {
                        if (request != token || !available()) return;
                        if (error != null) failure(error);
                        else status.setMessage(text("baseUse", Math.ceil(bytes / 104857.6) / 10));
                    }));
        }
    }

    private void save(BasePins.Pin old, boolean move) {
        if (!available()) return;
        int r;
        try { r = Integer.parseInt(radius.getValue()); }
        catch (NumberFormatException e) { r = 0; }
        if (r < 1 || r > 128 || name.getValue().isBlank()) {
            request++;
            status.setMessage(text("invalidBase"));
            return;
        }
        var pos = minecraft.player.blockPosition();
        change(new BasePins.Pin(session.identity.directory().getFileName().toString(),
                old == null || move ? pos.getX() : old.blockX(), old == null || move ? pos.getZ() : old.blockZ(),
                name.getValue(), r, old == null ? List.of() : old.previous()));
    }

    private void disk(boolean clear) {
        int token = ++request;
        CacheStorage.diskUsage(session.identity.root(), clear).whenComplete((bytes, error) ->
                minecraft.execute(() -> {
                    if (request != token || !available()) return;
                    if (error != null) failure(error);
                    else status.setMessage(text("diskUse", bytes >> 20, CacheSettings.get().diskMiB()));
                }));
    }

    private void change(BasePins.Pin pin) {
        if (!available()) return;
        var list = new ArrayList<>(session.pins);
        if (pin == null) list.remove(editing);
        else if (editing == list.size()) list.add(pin);
        else list.set(editing, pin);
        try {
            BasePins.set(session.identity.root(), minecraft.level.dimension().identifier().toString(), list);
            session.pins = List.copyOf(list);
            CacheStorage.flushSoon();
            first = editing / PAGE * PAGE;
            edit(-1);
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
        if (editing >= 0) edit(-1);
        else minecraft.gui.setScreen(parent);
    }
}
