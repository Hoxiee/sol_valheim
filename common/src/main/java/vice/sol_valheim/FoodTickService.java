package vice.sol_valheim;

import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import vice.sol_valheim.mixin.LivingEntityDamageAccessor;
import vice.sol_valheim.utils.RegistryHelper;

/**
 * The server-side per-tick food mechanics, lifted out of {@code PlayerEntityMixin} so the mixin is a
 * thin bridge - it owns the vanilla hooks and the per-player state, and hands that state to these
 * static, stateless steps. Nothing here reads {@code this}; every input is a parameter, which is what
 * makes the pieces readable in isolation and keeps the version-specific attribute plumbing in one
 * place rather than tangled through the tick body.
 * <p>
 * Server thread only, like the tick that calls it. The methods mutate the player's attributes and
 * effects and the {@link ValheimFoodData} they are handed; they never sync - the caller owns that.
 */
public final class FoodTickService
{
    /**
     * Re-application cadence for the empty-stomach debuffs. They used to be topped up every tick with
     * a 25-tick instance, which allocated a fresh {@code MobEffectInstance} 20 times a second for as
     * long as a player went hungry. The instance far outlives this gap, so refreshing every few ticks
     * is seamless and a fifth of the churn. Must stay well below the 25-tick duration below.
     */
    private static final int EMPTY_STOMACH_REFRESH_INTERVAL = 5;

    private FoodTickService() {}

    /**
     * Drives max health through an additive modifier rather than {@code setBaseValue}. Setting the
     * base value every tick permanently overwrote whatever other mods, potions or attribute gear had
     * put there, and it also fought anything that changed the base itself.
     * <p>
     * The modifier is re-applied whenever its stored amount differs from the wanted one - including
     * when something else replaced it under the same id, which would otherwise leave a stale value
     * in place forever.
     */
    public static void updateMaxHealth(Player player, float foodHealth) {
        var attribute = player.getAttribute(Attributes.MAX_HEALTH);
        if (attribute == null)
            return;

        double amount = Math.floor(foodHealth - getDefaultMaxHealth());
        var existing = attribute.getModifier(SOLValheim.FOOD_HEALTH_ID);

        if (existing == null || modifierAmount(existing) != amount) {
            if (existing != null)
                attribute.removeModifier(SOLValheim.FOOD_HEALTH_ID);

            // 1.21 drops the human readable name and keys modifiers by ResourceLocation
            #if PRE_CURRENT_MC_1_20_1
            attribute.addTransientModifier(new AttributeModifier(SOLValheim.FOOD_HEALTH_ID,
                    "sol_valheim_food_health", amount, opAddition()));
            #else
            attribute.addTransientModifier(new AttributeModifier(SOLValheim.FOOD_HEALTH_ID, amount,
                    opAddition()));
            #endif
        }

        var max = player.getMaxHealth();
        if (player.getHealth() > max)
            player.setHealth(max);
    }

    /**
     * Drives the death-granted Weakened effect. The counter lives on the food data (which survives
     * the respawn instance swap); this keeps a MULTIPLY_TOTAL modifier on max health and re-draws
     * the vanilla effect icon while it runs. Stateless against config changes: turning the feature
     * off, or the timer running out, removes both the modifier and the icon again.
     */
    public static void tickWeakened(Player player, ValheimFoodData data, ModConfig.Common config) {
        var attribute = player.getAttribute(Attributes.MAX_HEALTH);
        if (attribute == null)
            return;

        if (!config.weakenedOnDeath || data.weakenedTicks <= 0) {
            data.weakenedTicks = 0;
            if (attribute.getModifier(SOLValheim.WEAKENED_ID) != null)
                attribute.removeModifier(SOLValheim.WEAKENED_ID);

            // the icon is drawn from the surviving counter; without this it would keep counting
            // down next to a penalty that is already gone (config turned off mid-effect)
            var effect = RegistryHelper.effectHolder(SOLValheim.WEAKENED.get());
            if (player.hasEffect(effect))
                player.removeEffect(effect);
            return;
        }

        data.weakenedTicks--;

        var penalty = -Mth.clamp(config.weakenedHealthPenalty, 0f, 0.95f);
        var existing = attribute.getModifier(SOLValheim.WEAKENED_ID);
        if (existing == null || modifierAmount(existing) != penalty) {
            if (existing != null)
                attribute.removeModifier(SOLValheim.WEAKENED_ID);

            var op = opMultipliedTotal();

            #if PRE_CURRENT_MC_1_20_1
            attribute.addTransientModifier(new AttributeModifier(SOLValheim.WEAKENED_ID,
                    "sol_valheim_weakened", penalty, op));
            #else
            attribute.addTransientModifier(new AttributeModifier(SOLValheim.WEAKENED_ID, penalty, op));
            #endif
        }

        // the effect itself is cosmetic - the icon and its countdown; vanilla wipes it on death,
        // so it is quietly redrawn here from the surviving counter
        var weakened = RegistryHelper.effectHolder(SOLValheim.WEAKENED.get());
        var marker = player.getEffect(weakened);
        if (marker == null || Math.abs(marker.getDuration() - data.weakenedTicks) > 20)
            player.addEffect(new MobEffectInstance(weakened,
                    Math.max(1, data.weakenedTicks), 0, false, false, true));
    }

    public static void updateSpeedBoost(Player player, ModConfig.Common config, float foodHealth) {
        var attribute = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (attribute == null)
            return;

        var wanted = config.speedBoost > 0.01f && foodHealth >= config.speedBoostMinHearts * 2;
        var existing = attribute.getModifier(SOLValheim.SPEED_BUFF_ID);

        if (!wanted) {
            if (existing != null)
                attribute.removeModifier(SOLValheim.SPEED_BUFF_ID);
            return;
        }

        // re-apply when the configured amount changed, otherwise an edit would never take effect
        if (existing != null && modifierAmount(existing) == config.speedBoost)
            return;

        if (existing != null)
            attribute.removeModifier(SOLValheim.SPEED_BUFF_ID);

        attribute.addTransientModifier(SOLValheim.createSpeedBuffModifier());
    }

    /**
     * The client decides when it starts sprinting, but the server owns whether that sticks. Without
     * this a hacked or desynced client sprints forever on an empty stomach while LocalPlayerMixin
     * only ever stopped honest ones. Mirrors that gate's exceptions exactly.
     */
    public static void enforceSprint(Player player, ValheimFoodData data, ModConfig.Common config) {
        if (!config.sprintRequiresFood || !player.isSprinting())
            return;

        // flight ignores the rule and a fresh spawn gets a moment to run for cover
        if (player.getAbilities().mayfly || player.tickCount < config.respawnGracePeriod * 20)
            return;

        if (data.ItemEntries.isEmpty())
            player.setSprinting(false);
    }

    /**
     * Weakness, slowness and mining fatigue while every food slot is empty, levels from the config
     * (0 disables each). Reapplied statelessly like REAPPLY effects: a short instance topped up on a
     * cadence, so it lapses on its own about a second after the first bite. The sprint gate's
     * exceptions apply here too - flight ignores it and the respawn grace protects a fresh spawn.
     */
    public static void applyEmptyStomachDebuffs(Player player, ValheimFoodData data, ModConfig.Common config) {
        var weakness = config.emptyStomachWeakness;
        var slowness = config.emptyStomachSlowness;
        var fatigue = config.emptyStomachMiningFatigue;
        if (weakness <= 0 && slowness <= 0 && fatigue <= 0)
            return;

        // the instance outlives the gap, so a few ticks between top-ups is seamless
        if (player.tickCount % EMPTY_STOMACH_REFRESH_INTERVAL != 0)
            return;

        if (player.getAbilities().mayfly || player.isCreative()
                || player.tickCount < config.respawnGracePeriod * 20
                || !data.ItemEntries.isEmpty())
            return;

        // a short instance re-applied on a cadence, so it lapses soon after the first bite lands
        var duration = 25;
        if (weakness > 0)
            player.addEffect(new MobEffectInstance(MobEffects.WEAKNESS, duration, weakness - 1, false, false, true));
        if (slowness > 0)
            player.addEffect(new MobEffectInstance(MobEffects.MOVEMENT_SLOWDOWN, duration, slowness - 1, false, false, true));
        if (fatigue > 0)
            player.addEffect(new MobEffectInstance(MobEffects.DIG_SLOWDOWN, duration, fatigue - 1, false, false, true));
    }

    /**
     * Dispatches the configured {@link ModConfig.Common.FoodEffectMode} for every active dish and
     * the drink. ONCE never reaches here - nothing to maintain after the initial application.
     */
    public static void tickFoodEffects(Player player, ValheimFoodData data, ModConfig.Common config) {
        if (config.foodEffectMode == ModConfig.Common.FoodEffectMode.REAPPLY) {
            for (var entry : data.ItemEntries)
                reapplyFor(player, entry);

            if (data.DrinkSlot != null)
                reapplyFor(player, data.DrinkSlot);
            return;
        }

        for (var entry : data.ItemEntries)
            fadeFor(player, entry);

        if (data.DrinkSlot != null)
            fadeFor(player, data.DrinkSlot);
    }

    /**
     * FADE mode: the effect lasts the whole dish and its level steps down as the food depletes -
     * Strength 3 becomes 2, then 1, then vanishes with the last bite. The wanted level is simply
     * {@code ceil(remaining * level)}, so a level 3 dish sits at III above two thirds remaining, II
     * above one third, I after that. Stateless: the player's current instance is the only memory.
     */
    private static void fadeFor(Player player, ValheimFoodData.EatenFoodItem entry) {
        var config = ModConfig.getFoodConfig(entry.item);
        if (config == null || config.extraEffects.isEmpty() || entry.ticksLeft <= 0)
            return;

        int totalTime = config.getTime();
        float remaining = (float) entry.ticksLeft / totalTime;

        for (var effectConfig : config.extraEffects) {
            var effect = effectConfig.getEffect();
            // instant effects cannot be stretched over the remaining time, so they stay one-shot
            if (effect == null || effect.isInstantenous())
                continue;

            int levels = effectConfig.amplifier;
            int wantedAmp = Math.max(1, Math.min(levels, (int) Math.ceil(remaining * levels))) - 1;

            var current = player.getEffect(RegistryHelper.effectHolder(effect));
            // a stronger outside effect (beacon, potion) outranks the dish; wait for it to lapse
            if (current != null && current.getAmplifier() >= wantedAmp)
                continue;

            // hold this step until the next one would begin; the last step runs to the dish's end
            int boundary = (int) Math.ceil((wantedAmp) / (double) levels * totalTime);
            int duration = Math.max(1, Math.min(entry.ticksLeft, entry.ticksLeft - boundary));

            // silent re-application: no particle burst on every step, but the hud icon stays
            player.addEffect(new MobEffectInstance(RegistryHelper.effectHolder(effect), duration, wantedAmp, false, false, true));
        }
    }

    private static void reapplyFor(Player player, ValheimFoodData.EatenFoodItem entry) {
        var config = ModConfig.getFoodConfig(entry.item);
        if (config == null || config.extraEffects.isEmpty() || entry.ticksLeft <= 0)
            return;

        for (var effectConfig : config.extraEffects) {
            var effect = effectConfig.getEffect();
            // instant effects cannot be stretched over the remaining time, so they stay one-shot
            if (effect == null || effect.isInstantenous() || player.hasEffect(RegistryHelper.effectHolder(effect)))
                continue;

            var fullDuration = Math.max(1, Math.round(config.getTime() * effectConfig.duration));
            // an effect never outlives the dish that granted it
            var duration = Math.max(1, Math.min(fullDuration, entry.ticksLeft));
            var amplifier = Math.max(0, effectConfig.amplifier - 1);

            // silent re-application: no particle burst on every refresh, but the hud icon stays
            player.addEffect(new MobEffectInstance(RegistryHelper.effectHolder(effect), duration, amplifier, false, false, true));
        }
    }

    /**
     * Continuous food-driven regeneration, gated by the regen delay since the last hit. Rested
     * multiplies the rate. {@code regenSpeed} is passed in so the tick can compute it alongside
     * nutrition in one pass - see {@link ValheimFoodData#computeFoodStats()}.
     */
    public static void tickRegen(Player player, ModConfig.Common config, long gameTime, float regenSpeed) {
        var timeSinceHurt = gameTime - ((LivingEntityDamageAccessor) player).getLastDamageStamp();
        var period = Math.max(1, config.regenSpeedModifier);
        if (timeSinceHurt > config.regenDelay && player.tickCount % period == 0 && player.getHealth() < player.getMaxHealth()) {
            if (config.restedEnabled && player.hasEffect(RegistryHelper.effectHolder(SOLValheim.RESTED.get())))
                regenSpeed *= config.restedRegenMultiplier;

            player.heal(regenSpeed / 20f);
        }
    }

    /** The 20 health the attribute starts with - the holder API from 1.21 reads it through {@code value()}. */
    private static double getDefaultMaxHealth() {
        #if PRE_CURRENT_MC_1_20_1
        return Attributes.MAX_HEALTH.getDefaultValue();
        #else
        return Attributes.MAX_HEALTH.value().getDefaultValue();
        #endif
    }

    /** 1.20.5 turned AttributeModifier into a record - the accessor differs by target. */
    private static double modifierAmount(AttributeModifier modifier) {
        #if PRE_CURRENT_MC_1_20_1
        return modifier.getAmount();
        #else
        return modifier.amount();
        #endif
    }

    /** 1.20.5 renamed the additive operation alongside the multiply ones. */
    private static AttributeModifier.Operation opAddition() {
        #if PRE_CURRENT_MC_1_20_1
        return AttributeModifier.Operation.ADDITION;
        #else
        return AttributeModifier.Operation.ADD_VALUE;
        #endif
    }

    private static AttributeModifier.Operation opMultipliedTotal() {
        #if PRE_CURRENT_MC_1_20_1
        return AttributeModifier.Operation.MULTIPLY_TOTAL;
        #else
        return AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL;
        #endif
    }
}
