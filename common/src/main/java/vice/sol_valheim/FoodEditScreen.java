package vice.sol_valheim;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.Util;
import net.minecraft.world.item.ItemStack;
import vice.sol_valheim.utils.RegistryHelper;

#if PRE_CURRENT_MC_1_19_2
import com.mojang.blaze3d.vertex.PoseStack;
#elif POST_CURRENT_MC_1_20_1
import net.minecraft.client.gui.GuiGraphics;
#endif

import java.util.Locale;
import java.util.function.Consumer;

/**
 * The editor itself: one dish's inputs on the left, its effects and the resulting numbers on the
 * right, and a live preview between them.
 * <p>
 * What you edit here are the <em>inputs</em> - nutrition and the two modifiers - not the hearts and
 * minutes a tooltip shows. Those are worked out by {@link FoodBalance} from a budget, so typing 12
 * into "nutrition" does not mean twelve hearts, and the preview block is the whole point: it runs the
 * server's model, with the server's constants, on every keystroke. The pin fields are the escape
 * hatch, and are blank until you want one - a pinned axis skips the model entirely.
 * <p>
 * Nothing here is saved until Apply, and Apply only ever writes the six inputs plus the effect list:
 * the balanced results are never written back, or a second pass would re-weigh the mod's own output.
 */
public class FoodEditScreen extends Screen
{
    private static final int PANEL_W = 330;
    private static final int PANEL_H = 208;

    /** Effect rows on screen at once; the rest scroll. */
    private static final int VISIBLE_EFFECTS = 3;

    // panel relative geometry
    private static final int GRID_DY = 46;
    private static final int ROW_H = 19;
    private static final int LABEL_DX = 10;
    private static final int BOX_DX = 88;
    private static final int BOX_W = 64;
    private static final int BOX_H = 16;
    private static final int RIGHT_DX = 172;
    private static final int RIGHT_END_DX = 322;
    private static final int BUTTON_DY = 180;

    private static final int COLOR_TEXT = 0xFFE6E6E6;
    private static final int COLOR_MUTED = 0xFF9A9A9A;
    private static final int COLOR_PIN = 0xFF7FB7FF;
    private static final int COLOR_WARN = 0xFFFFB259;
    private static final int COLOR_BAD = 0xFFFF6B6B;
    private static final int COLOR_GOOD = 0xFF8ADB8A;

    /** How long a one line status message stays up. */
    private static final long STATUS_MS = 3000L;

    private final Screen parent;

    private FoodEditData data;
    private ItemStack icon;
    private FoodEditData.Preview preview;

    private int left;
    private int top;

    private int effectScroll;
    private boolean dirty;
    private boolean resetArmed;

    /**
     * Widget rebuilds are deferred to the next frame on purpose: a delete or add button runs inside
     * the click dispatch, which is iterating the very widget list {@code rebuildWidgets} clears.
     */
    private boolean needsRebuild;

    private String status;
    private int statusColor = COLOR_MUTED;
    private long statusAt;

    private Button applyButton;
    private Button resetButton;

    public FoodEditScreen(FoodEditData data, Screen parent) {
        super(Component.translatable("gui.sol_valheim.edit.title"));
        this.data = data;
        this.parent = parent;
        this.icon = stackOf(data.itemId);
    }

    /** A fresh record from the server - after an Apply or a Reset, or a second right click. */
    public void accept(FoodEditData incoming) {
        if (incoming == null)
            return;

        data = incoming;
        icon = stackOf(incoming.itemId);
        preview = null;
        dirty = false;
        resetArmed = false;
        setStatus("gui.sol_valheim.edit.synced", COLOR_GOOD);
        needsRebuild = true;
    }

    // ------------------------------------------------------------------ widgets

    @Override
    protected void init() {
        left = (this.width - PANEL_W) / 2;
        top = (this.height - PANEL_H) / 2;

        var gridY = top + GRID_DY;
        var boxX = left + BOX_DX;
        var rightX = left + RIGHT_DX;

        var nutritionBox = addBox(boxX, gridY, BOX_W, Integer.toString(data.nutrition), text -> {
            data.nutrition = Math.max(0, parseInt(text, data.nutrition));
            invalidate();
        });

        addBox(boxX, gridY + ROW_H, BOX_W, format(data.saturationModifier), text -> {
            data.saturationModifier = Math.max(0f, parseFloat(text, data.saturationModifier));
            invalidate();
        });

        addBox(boxX, gridY + ROW_H * 2, BOX_W, format(data.healthRegenModifier), text -> {
            data.healthRegenModifier = Math.max(0f, parseFloat(text, data.healthRegenModifier));
            invalidate();
        });

        // pins: blank means "leave this axis to the model", so an empty box is a value, not an error
        addBox(boxX, gridY + ROW_H * 3, BOX_W, data.pinnedHealth == null ? "" : Integer.toString(data.pinnedHealth), text -> {
            if (text.isBlank())
                data.pinnedHealth = null;
            else
                data.pinnedHealth = Math.max(0, parseInt(text, data.pinnedHealth == null ? 0 : data.pinnedHealth));
            invalidate();
        });

        // shown in seconds, stored in ticks - nobody balances a meal in twenty four thousandths
        addBox(boxX, gridY + ROW_H * 4, BOX_W, data.pinnedTime == null ? "" : format(data.pinnedTime / 20f), text -> {
            if (text.isBlank())
                data.pinnedTime = null;
            else {
                var seconds = parseFloat(text, data.pinnedTime == null ? 0f : data.pinnedTime / 20f);
                data.pinnedTime = Math.max(1, Math.round(seconds * 20f));
            }
            invalidate();
        });

        addBox(boxX, gridY + ROW_H * 5, BOX_W, data.pinnedRegen == null ? "" : format(data.pinnedRegen), text -> {
            if (text.isBlank())
                data.pinnedRegen = null;
            else
                data.pinnedRegen = Math.max(0f, parseFloat(text, data.pinnedRegen == null ? 0f : data.pinnedRegen));
            invalidate();
        });

        initEffectRows(rightX, gridY);
        initFooter();

        #if POST_CURRENT_MC_1_20_1
        setInitialFocus(nutritionBox);
        #endif
    }

    private void initEffectRows(int rightX, int gridY) {
        var count = data.effects.size();
        effectScroll = Mth.clamp(effectScroll, 0, Math.max(0, count - VISIBLE_EFFECTS));

        var scrollable = count > VISIBLE_EFFECTS;
        var up = addRenderableWidget(button(left + 270, gridY - 3, 16, 14, Component.literal("▲"), pressed -> scrollEffects(-1)));
        var down = addRenderableWidget(button(left + 288, gridY - 3, 16, 14, Component.literal("▼"), pressed -> scrollEffects(1)));
        up.active = scrollable && effectScroll > 0;
        down.active = scrollable && effectScroll < count - VISIBLE_EFFECTS;

        var add = addRenderableWidget(button(left + 306, gridY - 3, 16, 14, Component.literal("+"), pressed -> {
            if (data.effects.size() >= FoodEditData.MAX_EFFECTS)
                return;

            data.effects.add(new FoodEditData.Effect("minecraft:", 1f, 1));
            // jump to the row that was just added, or it lands off screen
            effectScroll = Math.max(0, data.effects.size() - VISIBLE_EFFECTS);
            invalidate();
            needsRebuild = true;
        }));
        add.active = count < FoodEditData.MAX_EFFECTS;

        for (int row = 0; row < VISIBLE_EFFECTS; row++) {
            final int index = effectScroll + row;
            if (index >= count)
                break;

            var effect = data.effects.get(index);
            var y = gridY + 14 + row * ROW_H;

            var idBox = new EditBox(this.font, rightX, y, 76, BOX_H, Component.empty());
            idBox.setMaxLength(96);
            idBox.setValue(effect.id);
            idBox.setTextColor(effectIdColor(effect.id));
            idBox.setResponder(text -> {
                effect.id = text.trim();
                // an unknown id is dropped on save, so say so while it is still being typed
                idBox.setTextColor(effectIdColor(effect.id));
                invalidate();
            });
            addRenderableWidget(idBox);

            addBox(rightX + 78, y, 30, format(effect.duration), text -> {
                effect.duration = Math.max(0f, parseFloat(text, effect.duration));
                invalidate();
            });

            addBox(rightX + 110, y, 22, Integer.toString(effect.amplifier), text -> {
                effect.amplifier = Math.max(1, parseInt(text, effect.amplifier));
                invalidate();
            });

            addRenderableWidget(button(rightX + 134, y + 1, 16, 14, Component.literal("×"), pressed -> {
                if (index >= data.effects.size())
                    return;

                data.effects.remove(index);
                invalidate();
                needsRebuild = true;
            }));
        }
    }

    private void initFooter() {
        var y = top + BUTTON_DY;
        var reachable = FoodEditNetwork.available();

        applyButton = addRenderableWidget(button(left + 7, y, 100, 20,
                Component.translatable("gui.sol_valheim.edit.apply"), pressed -> apply()));
        applyButton.active = reachable;

        resetButton = addRenderableWidget(button(left + 115, y, 100, 20,
                Component.translatable(resetArmed ? "gui.sol_valheim.edit.reset_confirm" : "gui.sol_valheim.edit.reset"),
                pressed -> reset()));
        // nothing authored means nothing to remove: the values already come from the generator
        resetButton.active = reachable && data.configAuthored;

        addRenderableWidget(button(left + 223, y, 100, 20,
                Component.translatable("gui.sol_valheim.edit.close"), pressed -> onClose()));
    }

    private EditBox addBox(int x, int y, int width, String value, Consumer<String> responder) {
        var box = new EditBox(this.font, x, y, width, BOX_H, Component.empty());
        box.setMaxLength(96);
        // value first, responder second - otherwise setValue reports a change nobody made
        box.setValue(value);
        box.setResponder(responder);
        return addRenderableWidget(box);
    }

    private Button button(int x, int y, int width, int height, Component message, Button.OnPress action) {
        #if PRE_CURRENT_MC_1_19_2
        return new Button(x, y, width, height, message, action);
        #elif POST_CURRENT_MC_1_20_1
        return Button.builder(message, action).bounds(x, y, width, height).build();
        #endif
    }

    // ------------------------------------------------------------------ actions

    private void apply() {
        FoodEditNetwork.apply(data);
        dirty = false;
        setStatus("gui.sol_valheim.edit.sent", COLOR_GOOD);
    }

    /** Two presses, because this throws away a hand tuned entry and the generator answers instead. */
    private void reset() {
        if (!resetArmed) {
            resetArmed = true;
            resetButton.setMessage(Component.translatable("gui.sol_valheim.edit.reset_confirm"));
            setStatus("gui.sol_valheim.edit.reset_arm", COLOR_WARN);
            return;
        }

        resetArmed = false;
        resetButton.setMessage(Component.translatable("gui.sol_valheim.edit.reset"));
        FoodEditNetwork.resetEntry(data.itemId);
        setStatus("gui.sol_valheim.edit.sent", COLOR_GOOD);
    }

    private void scrollEffects(int delta) {
        var next = Mth.clamp(effectScroll + delta, 0, Math.max(0, data.effects.size() - VISIBLE_EFFECTS));
        if (next == effectScroll)
            return;

        effectScroll = next;
        needsRebuild = true;
    }

    private void invalidate() {
        preview = null;
        dirty = true;
    }

    private FoodEditData.Preview preview() {
        if (preview == null)
            preview = data.preview();

        return preview;
    }

    private void setStatus(String key, int color) {
        status = Component.translatable(key).getString();
        statusColor = color;
        statusAt = Util.getMillis();
    }

    // ------------------------------------------------------------------ rendering

    /**
     * Only the dim sheet and the panel: the vanilla body is deliberately not called, so 1.21's
     * automatic background pass (which runs this from {@code super.render}) and the explicit call the
     * older versions need both end up drawing the same thing.
     */
    #if PRE_CURRENT_MC_1_19_2
    @Override
    public void renderBackground(PoseStack graphics) {
        drawPanel(graphics);
    }
    #elif MC_1_20_1
    @Override
    public void renderBackground(GuiGraphics graphics) {
        drawPanel(graphics);
    }
    #elif MC_1_21_1
    @Override
    public void renderBackground(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
        drawPanel(graphics);
    }
    #endif

    @Override
    public void render(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, int mouseX, int mouseY, float partialTick) {
        if (needsRebuild) {
            needsRebuild = false;
            rebuildWidgets();
        }

        #if PRE_CURRENT_MC_1_20_1
        // up to 1.20.1 a screen paints its own background; 1.21's super.render does it for us
        renderBackground(graphics);
        #endif

        super.render(graphics, mouseX, mouseY, partialTick);
        drawContent(graphics);
    }

    private void drawPanel(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics) {
        fillRect(graphics, 0, 0, this.width, this.height, 0xB4000000);
        fillRect(graphics, left, top, left + PANEL_W, top + PANEL_H, 0xF2101010);

        // one pixel frame
        fillRect(graphics, left, top, left + PANEL_W, top + 1, 0xFF4A4A4A);
        fillRect(graphics, left, top + PANEL_H - 1, left + PANEL_W, top + PANEL_H, 0xFF4A4A4A);
        fillRect(graphics, left, top, left + 1, top + PANEL_H, 0xFF4A4A4A);
        fillRect(graphics, left + PANEL_W - 1, top, left + PANEL_W, top + PANEL_H, 0xFF4A4A4A);

        // column divider, and a rule under the header
        fillRect(graphics, left + 162, top + GRID_DY - 6, left + 163, top + 160, 0x33FFFFFF);
        fillRect(graphics, left + 8, top + 30, left + PANEL_W - 8, top + 31, 0x33FFFFFF);
    }

    private void drawContent(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics) {
        var gridY = top + GRID_DY;
        var labelX = left + LABEL_DX;
        var rightX = left + RIGHT_DX;

        drawHeader(graphics, labelX, rightX);

        // left column: the three inputs, then the three pins
        drawText(graphics, label("nutrition"), labelX, gridY + 4, COLOR_TEXT);
        drawText(graphics, label("saturation"), labelX, gridY + ROW_H + 4, COLOR_TEXT);
        drawText(graphics, label("regen"), labelX, gridY + ROW_H * 2 + 4, COLOR_TEXT);
        drawText(graphics, label("pin_health"), labelX, gridY + ROW_H * 3 + 4, COLOR_PIN);
        drawText(graphics, label("pin_time"), labelX, gridY + ROW_H * 4 + 4, COLOR_PIN);
        drawText(graphics, label("pin_regen"), labelX, gridY + ROW_H * 5 + 4, COLOR_PIN);

        // right column: effects, then what the model makes of all of it
        drawText(graphics, Component.translatable("gui.sol_valheim.edit.effects",
                data.effects.size(), FoodEditData.MAX_EFFECTS).getString(), rightX, gridY, COLOR_TEXT);

        var result = preview();
        var resultY = gridY + 74;
        drawText(graphics, label("result"), rightX, resultY, COLOR_TEXT);
        drawRight(graphics, Component.translatable("gui.sol_valheim.edit.effort",
                        format((float) result.effortMultiplier())).getString(),
                left + RIGHT_END_DX, resultY, data.balanceEnabled ? COLOR_MUTED : COLOR_WARN);

        var halfHearts = result.halfHearts();
        drawText(graphics, Component.translatable("gui.sol_valheim.edit.preview.hearts",
                        format(halfHearts / 2f), halfHearts).getString() + pin(data.pinnedHealth != null),
                rightX, resultY + 12, 0xFFFF7A7A);
        drawText(graphics, Component.translatable("gui.sol_valheim.edit.preview.duration",
                        String.format(Locale.ROOT, "%.1f", result.minutes())).getString() + pin(data.pinnedTime != null),
                rightX, resultY + 22, 0xFFFFD479);
        drawText(graphics, Component.translatable("gui.sol_valheim.edit.preview.regen",
                        String.format(Locale.ROOT, "%.2f", result.regen())).getString() + pin(data.pinnedRegen != null),
                rightX, resultY + 32, 0xFFC08AFF);

        // one shared line: the legend normally, whatever just happened while it is fresh
        if (status != null && Util.getMillis() - statusAt < STATUS_MS)
            drawRight(graphics, status, left + RIGHT_END_DX, top + 164, statusColor);
        else
            drawText(graphics, label("legend"), labelX, top + 164, COLOR_MUTED);
    }

    private void drawHeader(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, int labelX, int rightX) {
        drawItem(graphics, icon, labelX - 1, top + 8);

        // the item is named and identified up front: a mis-aimed right click has to be visible
        // before anything is applied, not after
        var name = icon.isEmpty() ? data.itemId : icon.getHoverName().getString();
        drawText(graphics, trim(name, 200) + (dirty ? " *" : ""), labelX + 20, top + 9,
                dirty ? COLOR_WARN : COLOR_TEXT);
        drawText(graphics, trim(data.itemId, 220), labelX + 20, top + 20, COLOR_MUTED);

        if (!FoodEditNetwork.available())
            drawText(graphics, label("unavailable"), labelX, top + 35, COLOR_BAD);
        else if (data.datapackSourced)
            drawText(graphics, label("datapack"), labelX, top + 35, COLOR_WARN);
        else if (data.configAuthored)
            drawText(graphics, label("authored"), labelX, top + 35, COLOR_MUTED);
        else
            drawText(graphics, label("generated"), labelX, top + 35, COLOR_MUTED);

        if (!data.balanceEnabled)
            drawRight(graphics, label("balance_off"), left + RIGHT_END_DX, top + 9, COLOR_WARN);
    }

    // ------------------------------------------------------------------ input

    #if PRE_CURRENT_MC_1_20_1
    @Override
    public void tick() {
        super.tick();
        // the caret stops blinking without this, and EditBox lost the method in 1.21
        for (var child : children())
            if (child instanceof EditBox box)
                box.tick();
    }
    #endif

    #if PRE_CURRENT_MC_1_20_1
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        return scrollOverEffects(mouseX, mouseY, delta) || super.mouseScrolled(mouseX, mouseY, delta);
    }
    #elif MC_1_21_1
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        return scrollOverEffects(mouseX, mouseY, scrollY) || super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }
    #endif

    private boolean scrollOverEffects(double mouseX, double mouseY, double delta) {
        if (delta == 0 || data.effects.size() <= VISIBLE_EFFECTS)
            return false;

        var rowsTop = top + GRID_DY + 8;
        if (mouseX < left + RIGHT_DX - 6 || mouseX > left + RIGHT_END_DX
                || mouseY < rowsTop || mouseY > rowsTop + VISIBLE_EFFECTS * ROW_H)
            return false;

        scrollEffects(delta > 0 ? 1 : -1);
        return true;
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().setScreen(parent);
    }

    /** The editor sits on top of a viewer screen, so the world was already running. */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // ------------------------------------------------------------------ helpers

    private static String label(String name) {
        return Component.translatable("gui.sol_valheim.edit." + name).getString();
    }

    private static String pin(boolean pinned) {
        return pinned ? " ✎" : "";
    }

    private static int effectIdColor(String id) {
        return id.isBlank() || RegistryHelper.getMobEffect(id) != null ? 0xE0E0E0 : 0xFF6B6B;
    }

    private static ItemStack stackOf(String itemId) {
        var item = RegistryHelper.getItem(itemId);
        return item == null ? ItemStack.EMPTY : new ItemStack(item);
    }

    private String trim(String text, int width) {
        if (this.font.width(text) <= width)
            return text;

        var cut = text;
        while (!cut.isEmpty() && this.font.width(cut + "…") > width)
            cut = cut.substring(0, cut.length() - 1);

        return cut + "…";
    }

    /** Integral values lose their decimals - an editable field should read back the way it was typed. */
    private static String format(float value) {
        var text = String.format(Locale.ROOT, "%.3f", value);
        while (text.endsWith("0"))
            text = text.substring(0, text.length() - 1);

        return text.endsWith(".") ? text.substring(0, text.length() - 1) : text;
    }

    private static int parseInt(String text, int fallback) {
        var trimmed = text.trim();
        if (trimmed.isEmpty())
            return 0;

        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException error) {
            // half typed input is normal, so the old value simply stays
            return fallback;
        }
    }

    private static float parseFloat(String text, float fallback) {
        var trimmed = text.trim().replace(',', '.');
        if (trimmed.isEmpty())
            return 0f;

        try {
            var parsed = Float.parseFloat(trimmed);
            return Float.isFinite(parsed) ? parsed : fallback;
        } catch (NumberFormatException error) {
            return fallback;
        }
    }

    private void fillRect(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, int x1, int y1, int x2, int y2, int color) {
        #if PRE_CURRENT_MC_1_19_2
        fill(graphics, x1, y1, x2, y2, color);
        #elif POST_CURRENT_MC_1_20_1
        graphics.fill(x1, y1, x2, y2, color);
        #endif
    }

    private void drawText(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, String text, int x, int y, int color) {
        #if PRE_CURRENT_MC_1_19_2
        this.font.drawShadow(graphics, text, x, y, color);
        #elif POST_CURRENT_MC_1_20_1
        graphics.drawString(this.font, text, x, y, color);
        #endif
    }

    private void drawRight(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, String text, int right, int y, int color) {
        drawText(graphics, text, right - this.font.width(text), y, color);
    }

    private void drawItem(#if PRE_CURRENT_MC_1_19_2 PoseStack #elif POST_CURRENT_MC_1_20_1 GuiGraphics #endif graphics, ItemStack stack, int x, int y) {
        if (stack.isEmpty())
            return;

        #if PRE_CURRENT_MC_1_19_2
        Minecraft.getInstance().getItemRenderer().renderAndDecorateItem(stack, x, y);
        #elif POST_CURRENT_MC_1_20_1
        graphics.renderItem(stack, x, y);
        #endif
    }
}
