package vice.sol_valheim;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import vice.sol_valheim.utils.RegistryHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * One dish's editable record, as it travels between the server and the in-game editor.
 * <p>
 * This exists because the food sync deliberately sends only <em>derived</em> numbers - hearts,
 * duration, regeneration - and the editor has to work on the <em>inputs</em> that produce them:
 * nutrition, the two modifiers, the pins and the effect list. Those live in the server's config and
 * are of no use to a normal client, so they get their own round trip rather than being bolted onto
 * {@link SOLValheimNetwork}'s table.
 * <p>
 * Every model constant the server used travels with the record too, so the editor can run
 * {@link FoodBalance} locally and show what a value would become <em>before</em> it is saved. That is
 * the whole point of an editor rather than a config file: a balancing pass is a loop of "nudge,
 * look", and a round trip per nudge would make it unusable.
 * <p>
 * Transport agnostic on purpose - {@link #write} and {@link #read} take a plain
 * {@code FriendlyByteBuf}, which {@code RegistryFriendlyByteBuf} extends, so the same code serves the
 * raw-buffer channels up to 1.20.1 and the typed payloads from 1.21 on.
 */
public final class FoodEditData
{
    /** Effect rows the editor shows and the packet carries. Beyond this a dish is not being balanced. */
    public static final int MAX_EFFECTS = 8;

    public String itemId = "";

    // --- raw inputs: what the balance model actually reads ---
    public int nutrition;
    public float saturationModifier = 1f;
    public float healthRegenModifier = 1f;

    // --- pins; null means "leave this axis to the model" ---
    /** Ticks. */
    public Integer pinnedTime;
    /** Half hearts. */
    public Integer pinnedHealth;
    public Float pinnedRegen;

    public List<Effect> effects = new ArrayList<>();

    // --- provenance, so the editor can say up front whether an edit will take effect ---
    public boolean datapackSourced;
    public boolean configAuthored;

    // --- measured crafting effort for this dish, so the preview prices it like the server does ---
    public int effortVariety = 1;
    public int effortDepth;

    // --- the server's copy of every constant the preview needs; never the client's own config ---
    public boolean balanceEnabled = true;
    public float balancePivot = 13.7f;
    public float balanceEffortWeight = 0.3f;
    public float nutritionHealthModifier = 1f;
    public int maxFoodHealth = 40;
    public int maxSlots = 3;
    public int minFoodSeconds = 300;
    public int defaultTimer = 180;

    /** Mutable rather than a record: the editor edits these fields in place as you type. */
    public static final class Effect
    {
        public String id = "";
        public float duration = 1f;
        public int amplifier = 1;

        public Effect() {}

        public Effect(String id, float duration, int amplifier) {
            this.id = id;
            this.duration = duration;
            this.amplifier = amplifier;
        }
    }

    /** What the three axes come out as, plus the effort multiplier that got them there. */
    public record Preview(int halfHearts, int ticks, float regen, double effortMultiplier)
    {
        public float hearts() {
            return halfHearts / 2f;
        }

        public float minutes() {
            return ticks / (20f * 60f);
        }
    }

    // ------------------------------------------------------------------ server side

    /**
     * Reads everything the editor needs for {@code item} off the running server. Server side only:
     * the raw inputs and the effort table exist nowhere else.
     *
     * @return null when the item is not food as far as this mod is concerned
     */
    public static FoodEditData capture(Item item) {
        var config = SOLValheim.Config;
        if (config == null || item == null || !FoodConfigManager.isFoodLike(item))
            return null;

        var id = RegistryHelper.getItemId(item);
        if (id == null)
            return null;

        var entry = FoodConfigManager.authoredOrGenerated(item);
        if (entry == null)
            return null;

        var common = config.common;
        var data = new FoodEditData();
        data.itemId = id.toString();

        data.nutrition = entry.nutrition;
        data.saturationModifier = entry.saturationModifier;
        data.healthRegenModifier = entry.healthRegenModifier;

        if (entry.overrides != null) {
            data.pinnedTime = entry.overrides.time;
            data.pinnedHealth = entry.overrides.health;
            data.pinnedRegen = entry.overrides.regen;
        }

        if (entry.extraEffects != null) {
            for (var effect : entry.extraEffects) {
                if (effect == null || data.effects.size() >= MAX_EFFECTS)
                    continue;

                data.effects.add(new Effect(effect.ID == null ? "" : effect.ID, effect.duration, effect.amplifier));
            }
        }

        data.datapackSourced = FoodConfigManager.isDatapackSourced(item);
        data.configAuthored = common.foodConfigs.containsKey(data.itemId);

        var effort = FoodConfigManager.efforts().getOrDefault(item, FoodEffort.GATHERED);
        data.effortVariety = effort.variety();
        data.effortDepth = effort.depth();

        data.balanceEnabled = common.balanceFoodValues;
        data.balancePivot = common.balancePivot;
        data.balanceEffortWeight = common.balanceEffortWeight;
        data.nutritionHealthModifier = common.nutritionHealthModifier;
        data.maxFoodHealth = common.maxFoodHealth;
        data.maxSlots = common.maxSlots;
        data.minFoodSeconds = common.minFoodSeconds;
        data.defaultTimer = common.defaultTimer;

        return data;
    }

    /** The config entry this record describes, validated and ready to go into {@code foodConfigs}. */
    public ModConfig.Common.FoodConfig toFoodConfig() {
        var config = new ModConfig.Common.FoodConfig();
        config.nutrition = nutrition;
        // Float.parseFloat accepts NaN and infinities, and this record also comes back from an
        // untrusted client. Never let either survive into the persisted config.
        config.saturationModifier = Float.isFinite(saturationModifier) ? saturationModifier : 1f;
        config.healthRegenModifier = Float.isFinite(healthRegenModifier) ? healthRegenModifier : 1f;

        var safeRegen = pinnedRegen != null && Float.isFinite(pinnedRegen) ? pinnedRegen : null;
        if (pinnedTime != null || pinnedHealth != null || safeRegen != null) {
            config.overrides = new ModConfig.Common.OverridesConfig();
            config.overrides.time = pinnedTime;
            config.overrides.health = pinnedHealth;
            config.overrides.regen = safeRegen;
        }

        for (var effect : effects) {
            if (effect == null || effect.id == null || effect.id.isBlank())
                continue;

            var id = effect.id.trim();
            if (RegistryHelper.getMobEffect(id) == null)
                continue;

            var copied = new ModConfig.Common.MobEffectConfig();
            copied.ID = id;
            copied.duration = Float.isFinite(effect.duration) ? effect.duration : 1f;
            copied.amplifier = effect.amplifier;
            config.extraEffects.add(copied);
        }

        config.validate();
        return config;
    }

    // ------------------------------------------------------------------ preview

    /**
     * Reproduces, locally, exactly what the server's rebuild would resolve this record to.
     * <p>
     * The model itself is shared code - {@link FoodBalance} is pure math - so only the constants had
     * to travel. The legacy fallbacks below are hand rolled rather than calling
     * {@code FoodConfig.getTime()} and friends, because those read {@code SOLValheim.Config.common}
     * statically: on a client whose own config differs from the server's, the getters would quietly
     * preview the wrong numbers.
     */
    public Preview preview() {
        var entry = toFoodConfig();
        var common = scratchCommon();

        var effort = new FoodEffort.Effort(Math.max(1, effortVariety), Math.max(0, effortDepth));
        var multiplier = FoodEffort.multiplier(effort, balanceEffortWeight);

        if (balanceEnabled && !entry.isFullyPinned())
            FoodBalance.applyTo(entry, FoodBalance.shape(entry, balancePivot, multiplier), common);

        return new Preview(healthOf(entry, common), timeOf(entry, common), regenOf(entry),
                balanceEnabled ? multiplier : 1.0);
    }

    /** Rebuilt lazily and reused: a preview runs on every keystroke and every frame. */
    private ModConfig.Common scratch;

    private ModConfig.Common scratchCommon() {
        if (scratch == null)
            scratch = new ModConfig.Common();

        scratch.nutritionHealthModifier = nutritionHealthModifier;
        scratch.maxFoodHealth = maxFoodHealth;
        scratch.maxSlots = maxSlots;
        scratch.minFoodSeconds = minFoodSeconds;
        scratch.defaultTimer = defaultTimer;
        return scratch;
    }

    private static int timeOf(ModConfig.Common.FoodConfig entry, ModConfig.Common common) {
        if (entry.overrides != null && entry.overrides.time != null)
            return Math.max(1, entry.overrides.time);

        return (int) Math.max(common.defaultTimer * 20L * entry.saturationModifier * entry.nutrition,
                common.minFoodSeconds * 20L);
    }

    private static int healthOf(ModConfig.Common.FoodConfig entry, ModConfig.Common common) {
        if (entry.overrides != null && entry.overrides.health != null)
            return Math.max(0, entry.overrides.health);

        return Math.round(Math.max(entry.nutrition * common.nutritionHealthModifier, 2));
    }

    private static float regenOf(ModConfig.Common.FoodConfig entry) {
        if (entry.overrides != null && entry.overrides.regen != null)
            return Math.max(0f, entry.overrides.regen);

        return Mth.clamp(entry.nutrition * 0.10f * entry.healthRegenModifier, 0.25f, 2f);
    }

    // ------------------------------------------------------------------ transport

    public void write(FriendlyByteBuf buffer) {
        buffer.writeUtf(itemId == null ? "" : itemId, 256);

        buffer.writeVarInt(nutrition);
        buffer.writeFloat(saturationModifier);
        buffer.writeFloat(healthRegenModifier);

        // writeNullable only exists from 1.20.2 on, and a flag byte reads the same on every target
        buffer.writeBoolean(pinnedTime != null);
        if (pinnedTime != null)
            buffer.writeVarInt(pinnedTime);

        buffer.writeBoolean(pinnedHealth != null);
        if (pinnedHealth != null)
            buffer.writeVarInt(pinnedHealth);

        buffer.writeBoolean(pinnedRegen != null);
        if (pinnedRegen != null)
            buffer.writeFloat(pinnedRegen);

        var count = Math.min(effects.size(), MAX_EFFECTS);
        buffer.writeVarInt(count);
        for (int index = 0; index < count; index++) {
            var effect = effects.get(index);
            buffer.writeUtf(effect == null || effect.id == null ? "" : effect.id, 256);
            buffer.writeFloat(effect == null ? 1f : effect.duration);
            buffer.writeVarInt(effect == null ? 1 : effect.amplifier);
        }

        buffer.writeBoolean(datapackSourced);
        buffer.writeBoolean(configAuthored);

        buffer.writeVarInt(effortVariety);
        buffer.writeVarInt(effortDepth);

        buffer.writeBoolean(balanceEnabled);
        buffer.writeFloat(balancePivot);
        buffer.writeFloat(balanceEffortWeight);
        buffer.writeFloat(nutritionHealthModifier);
        buffer.writeVarInt(maxFoodHealth);
        buffer.writeVarInt(maxSlots);
        buffer.writeVarInt(minFoodSeconds);
        buffer.writeVarInt(defaultTimer);
    }

    public static FoodEditData read(FriendlyByteBuf buffer) {
        var data = new FoodEditData();
        data.itemId = buffer.readUtf(256);

        data.nutrition = buffer.readVarInt();
        data.saturationModifier = buffer.readFloat();
        data.healthRegenModifier = buffer.readFloat();

        data.pinnedTime = buffer.readBoolean() ? buffer.readVarInt() : null;
        data.pinnedHealth = buffer.readBoolean() ? buffer.readVarInt() : null;
        data.pinnedRegen = buffer.readBoolean() ? buffer.readFloat() : null;

        // clamped on read, not trusted: this decodes client-sent packets too
        var count = Mth.clamp(buffer.readVarInt(), 0, MAX_EFFECTS);
        for (int index = 0; index < count; index++)
            data.effects.add(new Effect(buffer.readUtf(256), buffer.readFloat(), buffer.readVarInt()));

        data.datapackSourced = buffer.readBoolean();
        data.configAuthored = buffer.readBoolean();

        data.effortVariety = buffer.readVarInt();
        data.effortDepth = buffer.readVarInt();

        data.balanceEnabled = buffer.readBoolean();
        data.balancePivot = buffer.readFloat();
        data.balanceEffortWeight = buffer.readFloat();
        data.nutritionHealthModifier = buffer.readFloat();
        data.maxFoodHealth = buffer.readVarInt();
        data.maxSlots = buffer.readVarInt();
        data.minFoodSeconds = buffer.readVarInt();
        data.defaultTimer = buffer.readVarInt();

        return data;
    }
}
