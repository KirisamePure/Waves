package dev.kirisame.waves.gui;

import dev.kirisame.waves.WavesClient;
import dev.kirisame.waves.config.WavesConfig;
import dev.kirisame.waves.iris.IrisBridge;
import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.text.Text;

public final class WavesScreen extends Screen {
    private final Screen parent;
    private int page;
    private boolean saveFailed;

    public WavesScreen(Screen parent) {
        super(Text.translatable("screen.waves.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int left = width / 2 - 150;
        int top = Math.max(66, height / 2 - 62);
        WavesConfig c = WavesClient.config;
        if (page == 0) {
            button(left, top, 148, toggle("enabled", c.enabled), () -> { c.enabled = !c.enabled; rebuild(); });
            if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")) {
                button(left + 152, top, 148, Text.translatable("screen.waves.shaders"),
                        () -> client.setScreen(IrisBridge.shaderScreen(this)));
            }
            slider(left, top + 26, "amplitude", 0, 2, () -> c.amplitude, v -> c.amplitude = v, "%.2f");
            slider(left + 152, top + 26, "wavelength", 8, 96, () -> c.wavelength, v -> c.wavelength = v, "%.1f");
            slider(left, top + 52, "speed", 0, 4, () -> c.speed, v -> c.speed = v, "%.2f");
            slider(left + 152, top + 52, "direction", 0, 360, () -> c.direction, v -> c.direction = v, "%.0f°");
            slider(left, top + 78, "sharpness", 0, 1, () -> c.sharpness, v -> c.sharpness = v, "%.2f");
            slider(left + 152, top + 78, "irregularity", 0, 1, () -> c.irregularity, v -> c.irregularity = v, "%.2f");
        } else if (page == 1) {
            slider(left, top, "rain", 1, 5, () -> c.rainMultiplier, v -> {
                c.rainMultiplier = v; c.thunderMultiplier = Math.max(v, c.thunderMultiplier);
            }, "%.1f×");
            slider(left + 152, top, "thunder", 1, 10, () -> c.thunderMultiplier,
                    v -> c.thunderMultiplier = Math.max(c.rainMultiplier, v), "%.1f×");
            slider(left, top + 26, "transition", .25, 30, () -> c.transitionSeconds, v -> c.transitionSeconds = v, "%.1f s");
            slider(left + 152, top + 26, "sea_level", -64, 320, () -> c.seaLevel, v -> c.seaLevel = Math.rint(v), "%.0f");
            button(left, top + 52, 148, toggle("sea_only", c.seaLevelOnly), () -> { c.seaLevelOnly = !c.seaLevelOnly; rebuild(); });
            button(left + 152, top + 52, 148, toggle("overworld", c.overworldOnly), () -> { c.overworldOnly = !c.overworldOnly; rebuild(); });
            button(left, top + 78, 300, Text.translatable("screen.waves.reset"), () -> { WavesClient.config = new WavesConfig(); rebuild(); });
        } else if (page == 2) {
            button(left, top, 148, toggle("shoreline", c.shorelineEnabled), () -> { c.shorelineEnabled = !c.shorelineEnabled; rebuild(); });
            button(left + 152, top, 148, toggle("splashes", c.splashes), () -> { c.splashes = !c.splashes; rebuild(); });
            slider(left, top + 26, "shore_fade", .5, 8, () -> c.shoreFade, v -> c.shoreFade = v, "%.1f");
            slider(left + 152, top + 26, "reflection", 0, 1, () -> c.reflection, v -> c.reflection = v, "%.2f");
            slider(left, top + 52, "foam", 0, 1.5, () -> c.foam, v -> c.foam = v, "%.2f");
            slider(left + 152, top + 52, "splash_density", 0, 1, () -> c.splashDensity, v -> c.splashDensity = v, "%.2f");
            button(left, top + 78, 300, Text.translatable("screen.waves.preset"), () -> {
                c.amplitude = .45; c.wavelength = 30; c.speed = 1.15; c.irregularity = .85;
                c.sharpness = .85; c.rainMultiplier = 2; c.thunderMultiplier = 6; rebuild();
            });
        }
        else if (page == 3) {
            button(left, top, 300, toggle("sounds", c.sounds), () -> { c.sounds = !c.sounds; rebuild(); });
            slider(left, top + 26, "sound_volume", 0, 1, () -> c.soundVolume, v -> c.soundVolume = v, "%.2f");
            slider(left + 152, top + 26, "splash_height", .25, 3, () -> c.splashHeight, v -> c.splashHeight = v, "%.2f×");
            slider(left, top + 52, "splash_size", .5, 3, () -> c.splashSize, v -> c.splashSize = v, "%.2f×");
            slider(left + 152, top + 52, "sound_distance", 8, 28, () -> c.soundDistance, v -> c.soundDistance = v, "%.0f");
        }
        else if (page == 4) {
            button(left, top, 300, toggle("runup", c.runupEnabled), () -> { c.runupEnabled = !c.runupEnabled; rebuild(); });
            slider(left, top + 26, "runup_reach", 1, 8, () -> c.runupReach, v -> c.runupReach = v, "%.1f");
            slider(left + 152, top + 26, "runup_opacity", .1, 1, () -> c.runupOpacity, v -> c.runupOpacity = v, "%.2f");
            slider(left, top + 52, "runup_retreat", .05, 4, () -> c.runupRetreat, v -> c.runupRetreat = v, "%.2f s");
            slider(left, top + 78, "runup_surge", 0, 2, () -> c.runupSurge, v -> c.runupSurge = v, "%.2f×");
            if (net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("iris")) {
                button(left + 152, top + 52, 148, toggle("runup_pack_water", c.runupPackWater), () -> { c.runupPackWater = !c.runupPackWater; rebuild(); })
                        .setTooltip(Tooltip.of(Text.translatable("tooltip.waves.runup_pack_water")));
            }
        } else {
            button(left, top, 148, toggle("wind", c.windEnabled), () -> { c.windEnabled = !c.windEnabled; rebuild(); });
            button(left + 152, top, 148, toggle("wind_shelter", c.windShelter), () -> { c.windShelter = !c.windShelter; rebuild(); });
            slider(left, top + 26, "wind_volume", 0, 1, () -> c.windVolume, v -> c.windVolume = v, "%.2f");
            slider(left + 152, top + 26, "wind_pitch", .6, 1.4, () -> c.windPitch, v -> c.windPitch = v, "%.2f");
            slider(left, top + 52, "wind_rain", 0, 1, () -> c.windRain, v -> { c.windRain = v; c.windThunder = Math.max(v, c.windThunder); }, "%.2f");
            slider(left + 152, top + 52, "wind_thunder", 0, 2, () -> c.windThunder, v -> c.windThunder = Math.max(c.windRain, v), "%.2f");
            slider(left, top + 78, "wind_gusts", 0, 1, () -> c.windGusts, v -> c.windGusts = v, "%.2f");
        }
        String next = switch (page) {
            case 0 -> "screen.waves.next";
            case 1 -> "screen.waves.shore_page";
            case 2 -> "screen.waves.sound_page";
            case 3 -> "screen.waves.runup_page";
            case 4 -> "screen.waves.wind_page";
            default -> "screen.waves.previous";
        };
        button(left, top + 108, 148, Text.translatable(next), () -> { page = (page + 1) % 6; rebuild(); });
        button(left + 152, top + 108, 148, Text.translatable("gui.done"), this::close);
        if (saveFailed) button(left, top + 134, 300, Text.translatable("screen.waves.discard_save"), () -> client.setScreen(parent));
    }

    private void rebuild() { clearChildren(); init(); }

    private static Text toggle(String key, boolean enabled) {
        return Text.translatable("option.waves." + key).append(": ").append(Text.translatable(enabled ? "options.on" : "options.off"));
    }

    private ButtonWidget button(int x, int y, int w, Text text, Runnable action) {
        return addDrawableChild(ButtonWidget.builder(text, ignored -> action.run()).dimensions(x, y, w, 20).build());
    }

    private void slider(int x, int y, String key, double min, double max,
                        DoubleSupplier get, DoubleConsumer set, String format) {
        SliderWidget widget = new SliderWidget(x, y, 148, 20, Text.empty(), (get.getAsDouble() - min) / (max - min)) {
            { updateMessage(); }
            @Override protected void updateMessage() {
                setMessage(Text.translatable("option.waves." + key).append(": ")
                        .append(String.format(Locale.ROOT, format, get.getAsDouble())));
            }
            @Override protected void applyValue() { set.accept(min + value * (max - min)); updateMessage(); }
        };
        widget.setTooltip(Tooltip.of(Text.translatable("tooltip.waves." + key)));
        addDrawableChild(widget);
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        // 1.21.10's Screen.renderWithTooltip already draws/blurs the background.
        super.render(context, mouseX, mouseY, delta);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, 16, 0xFFFFFFFF);
        String status = saveFailed ? "screen.waves.save_failed" : WavesClient.statusKey();
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable(status), width / 2, 31,
                (status.equals("screen.waves.active") || status.equals("screen.waves.native")) ? 0xFF7FE0C3 : 0xFFFFCC77);
        context.drawCenteredTextWithShadow(textRenderer, Text.translatable("screen.waves.diagnostics",
                String.format(Locale.ROOT, "%.2f", WavesClient.amplitude()),
                String.format(Locale.ROOT, "%.0f", WavesClient.config.seaLevel),
                String.format(Locale.ROOT, "%.2f", WavesClient.config.speed)), width / 2, 45, 0xFFB6C4D2);
        if (height >= 240) context.drawCenteredTextWithShadow(textRenderer, Text.translatable("screen.waves.note"), width / 2, height - 20, 0xFFB6C4D2);
    }

    @Override
    public void close() {
        if (!WavesClient.STORE.save(WavesClient.config)) { saveFailed = true; rebuild(); return; }
        client.setScreen(parent);
    }

    @Override public boolean shouldPause() { return false; }
}
