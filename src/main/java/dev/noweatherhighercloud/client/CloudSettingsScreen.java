package dev.noweatherhighercloud.client;

import dev.noweatherhighercloud.config.ConfigManager;
import dev.noweatherhighercloud.config.ModConfig;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.Element;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.CyclingButtonWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.resource.language.I18n;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.Text;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * in-game settings screen for the custom clouds.
 *
 * all edits are made against a deep copy of the live config and are
 * committed (sanitized, written to config/noweatherhighercloud.json and
 * hot-reloaded into the renderers) when the screen is closed - whether via
 * the Done button, ESC or a window resize. the game keeps running while the
 * screen is open ({@link #shouldPause()} is false).
 *
 * layout: the panel fills the space between the title and the (fixed) Done
 * button; when the two columns of controls do not fit, the content area
 * scrolls with the mouse wheel and a scrollbar is drawn. numeric settings
 * that benefit from values beyond the slider range (height, thickness, tower
 * height, render distance) have a text field for direct entry; typed values
 * are clamped to the hard limits enforced by {@code ConfigManager.sanitize}.
 */
public class CloudSettingsScreen extends Screen {
    private static final int COLUMN_W = 150;
    private static final int SLIDER_W = 92;
    private static final int FIELD_GAP = 2;
    private static final int FIELD_W = COLUMN_W - SLIDER_W - FIELD_GAP;
    private static final int ROW_PITCH = 24;
    private static final int PANEL_PADDING = 12;
    private static final int PANEL_W = COLUMN_W * 2 + PANEL_PADDING * 3;
    private static final int ROWS = 11;
    private static final int CONTENT_H = ROWS * ROW_PITCH - (ROW_PITCH - 20);
    private static final int SCROLL_STEP = 28;

    /** deep copy of the live config; committed via ConfigManager.apply on close */
    private final ModConfig config;
    private boolean applied;

    /** widgets inside the scrollable content area, with their row index */
    private final List<ContentItem> content = new ArrayList<>();
    /** text fields whose content is parsed (and clamped) when the screen closes */
    private final List<ManualField> manualFields = new ArrayList<>();

    private int panelX;
    private int panelTop;
    private int panelBottom;
    private int contentTop;
    private int contentBottom;
    private int maxScroll;
    private int scrollY;

    private ButtonWidget doneButton;
    @Nullable
    private TextFieldWidget seedField;

    public CloudSettingsScreen() {
        super(Text.translatable("noweatherhighercloud.settings.title"));
        this.config = ConfigManager.copy(ConfigManager.get());
    }

    @Override
    public void removed() {
        super.removed();
        if (this.applied) {
            return;
        }
        this.applied = true;
        this.commitFields();
        ConfigManager.apply(this.config);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    protected void init() {
        ModConfig.Clouds clouds = this.config.clouds;
        // on a re-init (window resize) the widgets are rebuilt from the
        // working config: parse pending field text first so typed values
        // survive the rebuild (no-op on the very first init)
        this.commitFields();
        this.content.clear();
        this.manualFields.clear();

        this.panelX = Math.max(4, (this.width - PANEL_W) / 2);
        this.panelTop = 30;
        this.panelBottom = Math.max(this.panelTop + 80, this.height - 38);
        this.contentTop = this.panelTop + PANEL_PADDING;
        this.contentBottom = Math.max(this.contentTop + 20, this.panelBottom - PANEL_PADDING);
        this.maxScroll = Math.max(0, CONTENT_H - (this.contentBottom - this.contentTop));
        this.scrollY = Math.max(0, Math.min(this.scrollY, this.maxScroll));

        int left = this.panelX + PANEL_PADDING;
        int right = left + COLUMN_W + PANEL_PADDING;

        // left column: toggles and mode pickers (rows 0..7)
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.enabled"),
                clouds.enabled, v -> clouds.enabled = v), 0);
        addRow(cycle(left, Text.translatable("noweatherhighercloud.settings.style"),
                clouds.style, ModConfig.Style.values(),
                s -> Text.translatable("noweatherhighercloud.settings.style." + s.name().toLowerCase(Locale.ROOT)),
                v -> clouds.style = v), 1);
        addRow(cycle(left, Text.translatable("noweatherhighercloud.settings.quality"),
                clouds.quality, ModConfig.Quality.values(),
                q -> Text.translatable("noweatherhighercloud.settings.quality." + q.name().toLowerCase(Locale.ROOT)),
                v -> clouds.quality = v), 2);
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.weatherReactive"),
                clouds.weatherReactive, v -> clouds.weatherReactive = v), 3);
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.biomeWeather"),
                clouds.biomeWeather, v -> clouds.biomeWeather = v), 4);
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.snowInside"),
                clouds.snowInside, v -> clouds.snowInside = v), 5);
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.hideVanillaClouds"),
                clouds.hideVanillaClouds, v -> clouds.hideVanillaClouds = v), 6);
        addRow(toggle(left, Text.translatable("noweatherhighercloud.settings.lodOcclusion"),
                clouds.lodOcclusion, v -> clouds.lodOcclusion = v), 7);

        // right column: numeric settings (rows 0..10)
        addNumberRow(right, 0, 64, 512, ConfigManager.HEIGHT_MIN, ConfigManager.HEIGHT_MAX, clouds.height,
                "noweatherhighercloud.settings.height", INTEGER_FORMAT, v -> clouds.height = v);
        addNumberRow(right, 1, 8, 256, ConfigManager.THICKNESS_MIN, ConfigManager.THICKNESS_MAX, clouds.thickness,
                "noweatherhighercloud.settings.thickness", INTEGER_FORMAT, v -> clouds.thickness = v);
        addRow(new ValueSlider(right, COLUMN_W, 0, 100, clouds.coverage * 100.0,
                "noweatherhighercloud.settings.coverage", PERCENT_FORMAT,
                v -> clouds.coverage = (float) (v / 100.0)), 2);
        addRow(new ValueSlider(right, COLUMN_W, 0, 100, clouds.density * 100.0,
                "noweatherhighercloud.settings.density", PERCENT_FORMAT,
                v -> clouds.density = (float) (v / 100.0)), 3);
        addRow(new ValueSlider(right, COLUMN_W, 0, 100, clouds.overcastCoverage * 100.0,
                "noweatherhighercloud.settings.overcastCoverage", PERCENT_FORMAT,
                v -> clouds.overcastCoverage = (float) (v / 100.0)), 4);
        addRow(new ValueSlider(right, COLUMN_W, 0, 100, clouds.overcastVariation * 100.0,
                "noweatherhighercloud.settings.overcastVariation", PERCENT_FORMAT,
                v -> clouds.overcastVariation = (float) (v / 100.0)), 5);
        addNumberRow(right, 6, 0, 512, ConfigManager.TOWER_MIN, ConfigManager.TOWER_MAX, clouds.towerHeight,
                "noweatherhighercloud.settings.towerHeight", INTEGER_FORMAT, v -> clouds.towerHeight = v);
        addNumberRow(right, 7, 64, 2048, ConfigManager.RENDER_DISTANCE_MIN, ConfigManager.RENDER_DISTANCE_MAX, clouds.renderDistance,
                "noweatherhighercloud.settings.renderDistance", INTEGER_FORMAT,
                v -> clouds.renderDistance = (int) Math.round(v));
        // wind speed is stored as a double in 0..2; the slider works in 0..20 (0.1 steps)
        addRow(new ValueSlider(right, COLUMN_W, 0, 20, clouds.windSpeed * 10.0,
                "noweatherhighercloud.settings.windSpeed", v -> String.format(Locale.ROOT, "%.1f", v / 10.0),
                v -> clouds.windSpeed = v / 10.0), 8);
        // volumetric density multiplier: 0.1..4.0 in 0.1 steps (slider works 1..40)
        addRow(new ValueSlider(right, COLUMN_W, 1, 40, clouds.volumetricDensity * 10.0,
                "noweatherhighercloud.settings.volumetricDensity", v -> String.format(Locale.ROOT, "%.1f", v / 10.0),
                v -> clouds.volumetricDensity = v / 10.0), 9);
        this.seedField = new TextFieldWidget(this.textRenderer, right + 40, 0,
                COLUMN_W - 40, 20, Text.translatable("noweatherhighercloud.settings.seed"));
        this.seedField.setMaxLength(20); // Long.MIN_VALUE including the sign
        this.seedField.setText(String.valueOf(clouds.seed));
        addRow(this.seedField, 10);

        // fixed Done button below the panel; kept out of the drawable list so
        // the scroll-area scissor does not clip it - it is rendered manually
        this.doneButton = ButtonWidget.builder(ScreenTexts.DONE, button -> this.close())
                .dimensions(this.width / 2 - 50, this.height - 30, 100, 20)
                .build();
        this.addSelectableChild(this.doneButton);

        this.layoutContent();
    }

    /**
     * parses the manual-entry text fields and the seed field into the working
     * config; invalid text keeps the current value. values outside the hard
     * limits are clamped (the same limits ConfigManager.sanitize enforces).
     */
    private void commitFields() {
        for (ManualField mf : this.manualFields) {
            // the fields show whole numbers: writing back an untouched one
            // would round a fractional value from the JSON file
            if (mf.field().getText().equals(mf.initialText())) {
                continue;
            }
            try {
                double v = Double.parseDouble(mf.field().getText().trim());
                mf.setter().accept(Math.max(mf.min(), Math.min(mf.max(), v)));
            } catch (NumberFormatException ignored) {
                // invalid text: keep the value the slider last wrote
            }
        }
        if (this.seedField != null) {
            try {
                this.config.clouds.seed = Long.parseLong(this.seedField.getText().trim());
            } catch (NumberFormatException ignored) {
                // invalid seed text: keep the previous value
            }
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (this.maxScroll <= 0
                || mouseX < this.panelX || mouseX > this.panelX + PANEL_W) {
            return false;
        }
        int next = Math.max(0, Math.min(this.maxScroll,
                this.scrollY - (int) Math.round(verticalAmount * SCROLL_STEP)));
        if (next == this.scrollY) {
            return false;
        }
        this.scrollY = next;
        this.layoutContent();
        return true;
    }

    /**
     * rows scrolled out of the panel are only clipped visually; without this
     * they would still take clicks, including those meant for the Done button
     */
    @Override
    public Optional<Element> hoveredElement(double mouseX, double mouseY) {
        if (mouseY >= this.contentTop && mouseY < this.contentBottom) {
            return super.hoveredElement(mouseX, mouseY);
        }
        return this.doneButton.isMouseOver(mouseX, mouseY) ? Optional.of(this.doneButton) : Optional.empty();
    }

    /** positions all content widgets vertically according to the current scroll offset */
    private void layoutContent() {
        for (ContentItem item : this.content) {
            item.widget().setY(this.contentTop + item.row() * ROW_PITCH - this.scrollY);
        }
    }

    @Override
    public void renderBackground(DrawContext context, int mouseX, int mouseY, float deltaTicks) {
        context.fill(0, 0, this.width, this.height, 0x90000000);
        context.fill(this.panelX, this.panelTop, this.panelX + PANEL_W, this.panelBottom, 0xD014141A);
        // text colors need an explicit alpha: 0xRRGGBB is fully transparent
        context.drawCenteredTextWithShadow(this.textRenderer, this.title, this.width / 2, 8, 0xFFFFFFFF);
        context.drawCenteredTextWithShadow(this.textRenderer,
                Text.translatable("noweatherhighercloud.settings.hint"), this.width / 2, 19, 0xFFA0A0A0);
        if (this.maxScroll > 0) {
            int areaH = this.contentBottom - this.contentTop;
            int thumbH = Math.max(18, areaH * areaH / CONTENT_H);
            int travel = areaH - thumbH;
            int thumbY = this.contentTop + (int) ((long) this.scrollY * travel / this.maxScroll);
            int sx = this.panelX + PANEL_W - 7;
            context.fill(sx, this.contentTop, sx + 3, this.contentBottom, 0x30FFFFFF);
            context.fill(sx, thumbY, sx + 3, thumbY + thumbH, 0x90FFFFFF);
        }
    }

    @Override
    public void render(DrawContext context, int mouseX, int mouseY, float deltaTicks) {
        // clip the scrollable content to the panel interior
        context.enableScissor(this.panelX, this.contentTop, this.panelX + PANEL_W, this.contentBottom);
        if (this.seedField != null) {
            context.drawTextWithShadow(this.textRenderer,
                    Text.translatable("noweatherhighercloud.settings.seed"),
                    this.seedField.getX() - 40, this.seedField.getY() + 6, 0xFFFFFFFF);
        }
        super.render(context, mouseX, mouseY, deltaTicks);
        context.disableScissor();
        // the Done button lives outside the scissor region (it is not a
        // drawable child), so it is rendered here unclipped
        this.doneButton.render(context, mouseX, mouseY, deltaTicks);
    }

    private void addRow(ClickableWidget widget, int row) {
        addDrawableChild(widget);
        this.content.add(new ContentItem(widget, row));
    }

    /**
     * adds a slider row; with {@code manual} semantics the row also gets a
     * text field for direct entry of values beyond the slider range.
     */
    private void addNumberRow(int x, int row, double sliderMin, double sliderMax,
                              double hardMin, double hardMax, double current,
                              String labelKey, IntFunction<String> formatter, DoubleConsumer setter) {
        ValueSlider slider = new ValueSlider(x, SLIDER_W, sliderMin, sliderMax, current,
                labelKey, formatter, setter);
        addRow(slider, row);
        TextFieldWidget field = new TextFieldWidget(this.textRenderer,
                x + SLIDER_W + FIELD_GAP, 0, FIELD_W, 20, Text.empty());
        field.setMaxLength(7);
        field.setText(formatter.apply((int) Math.round(current)));
        addRow(field, row);
        slider.linkField(field);
        this.manualFields.add(new ManualField(field, field.getText(), setter, hardMin, hardMax));
    }

    private CyclingButtonWidget<Boolean> toggle(int x, Text label, boolean value, Consumer<Boolean> setter) {
        return CyclingButtonWidget
                .onOffBuilder(Text.translatable("options.on"), Text.translatable("options.off"), value)
                .build(x, 0, COLUMN_W, 20, label, (button, v) -> setter.accept(v));
    }

    private <T> CyclingButtonWidget<T> cycle(int x, Text label, T value, T[] values,
                                             Function<T, Text> valueText, Consumer<T> setter) {
        return CyclingButtonWidget.<T>builder(valueText, value)
                .values(values)
                .build(x, 0, COLUMN_W, 20, label, (button, v) -> setter.accept(v));
    }

    private static final IntFunction<String> INTEGER_FORMAT = v -> Integer.toString(v);
    private static final IntFunction<String> PERCENT_FORMAT = v -> v + "%";

    private record ContentItem(ClickableWidget widget, int row) {
    }

    private record ManualField(TextFieldWidget field, String initialText, DoubleConsumer setter, double min, double max) {
    }

    /**
     * slider over an arbitrary numeric range; {@code value} (0..1) is mapped
     * to [min, max] and written to the working config through {@code setter}.
     * when linked to a manual-entry text field, the field mirrors the slider
     * value while it is being dragged (the field content is parsed on close).
     */
    private final class ValueSlider extends SliderWidget {
        private final double min;
        private final double max;
        private final String labelKey;
        private final IntFunction<String> formatter;
        private final DoubleConsumer setter;
        @Nullable
        private TextFieldWidget field;

        ValueSlider(int x, int width, double min, double max, double current,
                    String labelKey, IntFunction<String> formatter, DoubleConsumer setter) {
            super(x, 0, width, 20, Text.empty(),
                    // clamp for display only: an out-of-range configured value
                    // stays untouched until the slider is actually moved
                    Math.max(0.0, Math.min(1.0, (current - min) / (max - min))));
            this.min = min;
            this.max = max;
            this.labelKey = labelKey;
            this.formatter = formatter;
            this.setter = setter;
            this.updateMessage();
        }

        void linkField(TextFieldWidget field) {
            this.field = field;
        }

        @Override
        protected void updateMessage() {
            String text = this.formatter.apply(this.steppedValue());
            this.message = Text.literal(I18n.translate(this.labelKey) + ": " + text);
            if (this.field != null) {
                this.field.setText(text);
            }
        }

        @Override
        protected void applyValue() {
            this.setter.accept(this.steppedValue());
        }

        /** the value in whole steps, so what is stored is what the label shows */
        private int steppedValue() {
            return (int) Math.round(this.min + this.value * (this.max - this.min));
        }
    }
}