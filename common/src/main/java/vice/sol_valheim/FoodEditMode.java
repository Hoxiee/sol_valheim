package vice.sol_valheim;

import dev.architectury.event.events.common.LifecycleEvent;
import dev.architectury.event.events.common.PlayerEvent;
import net.minecraft.server.level.ServerPlayer;

import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who is currently allowed to right-click a dish in the recipe viewer and rewrite its numbers.
 * <p>
 * The server owns this, not the client: the flag is what gates every write, so a client asking
 * nicely is not enough. It rides to the client inside {@link ServerFlagsPayload} purely so the
 * client knows whether to <em>offer</em> the interaction - the answer that matters is re-checked on
 * arrival of each edit packet, because the mode can be revoked between opening the screen and
 * pressing Apply.
 * <p>
 * Deliberately in-memory and per-session. Edit mode is a balancing tool, and a permission that
 * survives a restart unnoticed is a permission nobody remembers granting.
 */
public final class FoodEditMode
{
    /** Touched from the command thread and the network thread alike. */
    private static final Set<UUID> EDITING = ConcurrentHashMap.newKeySet();

    private FoodEditMode() {}

    static void init() {
        PlayerEvent.PLAYER_QUIT.register(player -> {
            if (player != null)
                EDITING.remove(player.getUUID());
        });
        LifecycleEvent.SERVER_STOPPED.register(server -> EDITING.clear());
    }

    public static boolean isEditing(ServerPlayer player) {
        return player != null && EDITING.contains(player.getUUID());
    }

    /**
     * @return true when the player may edit afterwards. Losing the permission level drops the flag
     *         even if the caller asked to enable it.
     */
    public static boolean set(ServerPlayer player, boolean editing) {
        if (player == null)
            return false;

        if (editing && player.hasPermissions(2)) {
            EDITING.add(player.getUUID());
            return true;
        }

        EDITING.remove(player.getUUID());
        return false;
    }

    public static boolean toggle(ServerPlayer player) {
        return set(player, !isEditing(player));
    }

    /** Everyone currently in edit mode. Diagnostic only. */
    public static Set<UUID> editors() {
        return Collections.unmodifiableSet(EDITING);
    }
}
