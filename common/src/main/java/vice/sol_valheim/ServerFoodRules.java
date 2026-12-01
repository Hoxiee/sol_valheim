package vice.sol_valheim;

import net.minecraft.util.Mth;

/**
 * The common-config values the server owns but the client's own gates have to answer with.
 * <p>
 * Eating eligibility is decided in two places: the server refuses a bite in {@code eatItem}, and the
 * client predicts the same answer in {@code Item#use} so the use packet is never sent for a meal the
 * server would reject. The prediction reads the eat-again thresholds, and those live in the common
 * config - which on a modpack client is not necessarily the server's file. The server therefore sends
 * them with the flags packet, and this holder lets the shared food code read the synced copy without
 * pulling client-only classes onto the server.
 * <p>
 * No synced values means "nothing has told us otherwise": the local config wins, which is exactly the
 * singleplayer and dedicated-server behaviour.
 */
public final class ServerFoodRules
{
    /** Set by {@link SOLValheimClient#acceptFlags} on the client; null until a server says otherwise. */
    private static volatile Float eatAgainPercentage;
    private static volatile Integer eatAgainMinSeconds;

    private ServerFoodRules() {}

    static void accept(float percentage, int minSeconds) {
        eatAgainPercentage = Mth.clamp(percentage, 0f, 1f);
        eatAgainMinSeconds = Math.max(0, minSeconds);
    }

    /** Called when leaving a world, so one server's rules cannot leak into the next. */
    static void clear() {
        eatAgainPercentage = null;
        eatAgainMinSeconds = null;
    }

    /** Fraction of a dish's lifetime below which it may be replaced. */
    public static float eatAgainPercentage() {
        var synced = eatAgainPercentage;
        if (synced != null)
            return synced;

        var config = SOLValheim.Config;
        return config == null ? 0.25f : config.common.eatAgainPercentage;
    }

    /** Seconds of a dish's lifetime left below which it may always be replaced. */
    public static int eatAgainMinSeconds() {
        var synced = eatAgainMinSeconds;
        if (synced != null)
            return synced;

        var config = SOLValheim.Config;
        return config == null ? 60 : config.common.eatAgainMinSeconds;
    }
}
