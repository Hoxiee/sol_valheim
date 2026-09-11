package vice.sol_valheim;

import dev.architectury.networking.NetworkManager;
import dev.architectury.platform.Platform;
import dev.architectury.utils.Env;
import me.shedaniel.autoconfig.AutoConfig;
#if PRE_CURRENT_MC_1_20_1
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
#endif
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import vice.sol_valheim.utils.RegistryHelper;

/**
 * The food editor's own round trip: the raw inputs down, an edit back up.
 * <p>
 * Separate from {@link SOLValheimNetwork} because it carries the opposite thing. That one pushes
 * resolved numbers to every client on join; this one answers one admin, on request, with the inputs
 * behind those numbers - and accepts a write, which is why every packet is re-checked against both
 * the permission level and {@link FoodEditMode} on arrival rather than trusting the client that only
 * showed the screen because the server said it could.
 */
public final class FoodEditNetwork
{
    public static final ResourceLocation EDIT_DATA = RegistryHelper.of(SOLValheim.MOD_ID, "food_edit_data");
    public static final ResourceLocation EDIT_ACTION = RegistryHelper.of(SOLValheim.MOD_ID, "food_edit_action");

    public static final int ACTION_REQUEST = 0;
    public static final int ACTION_APPLY = 1;
    public static final int ACTION_RESET = 2;

    private FoodEditNetwork() {}

    /**
     * C2S receivers, plus the S2C type on a dedicated server. Must run during common init: on
     * NeoForge, Architectury defers every registration into {@code RegisterPayloadHandlersEvent},
     * so anything registered from a send path arrives after that event has already fired and is
     * silently dropped.
     */
    public static void registerServerReceivers() {
        #if PRE_CURRENT_MC_1_20_1
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, EDIT_ACTION, (buffer, context) -> {
            // drain the buffer on the network thread, act on the server thread
            var action = buffer.readByte();
            var itemId = buffer.readUtf(256);
            var data = buffer.readBoolean() ? FoodEditData.read(buffer) : null;
            var player = context.getPlayer();

            context.queue(() -> handle(player instanceof ServerPlayer server ? server : null, action, itemId, data));
        });
        #elif MC_1_21_1
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, FoodEditPayloads.Action.TYPE,
                FoodEditPayloads.Action.CODEC, (payload, context) -> {
                    var player = context.getPlayer();
                    context.queue(() -> handle(player instanceof ServerPlayer server ? server : null,
                            payload.action(), payload.itemId(), payload.data()));
                });

        // A client registers the S2C type by registering its receiver; a dedicated server has no
        // receiver to register, so the type has to be declared here - and here specifically, because
        // by the time anything wants to send, the registration window has closed.
        if (Platform.getEnvironment() == Env.SERVER)
            NetworkManager.registerS2CPayloadType(FoodEditPayloads.Data.TYPE, FoodEditPayloads.Data.CODEC);
        #endif
    }

    /** Must only be called from client initialisation - S2C receivers do not exist on a server. */
    public static void registerClientReceivers() {
        #if PRE_CURRENT_MC_1_20_1
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, EDIT_DATA, (buffer, context) -> {
            var data = FoodEditData.read(buffer);
            context.queue(() -> FoodEditClient.acceptData(data));
        });
        #elif MC_1_21_1
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, FoodEditPayloads.Data.TYPE,
                FoodEditPayloads.Data.CODEC,
                (payload, context) -> context.queue(() -> FoodEditClient.acceptData(payload.data())));
        #endif
    }

    // ------------------------------------------------------------------ client to server

    /** True when the server on the other end speaks this channel at all. */
    public static boolean available() {
        #if PRE_CURRENT_MC_1_20_1
        return NetworkManager.canServerReceive(EDIT_ACTION);
        #elif MC_1_21_1
        return NetworkManager.canServerReceive(FoodEditPayloads.Action.TYPE);
        #endif
    }

    public static void requestEdit(String itemId) {
        send(ACTION_REQUEST, itemId, null);
    }

    public static void apply(FoodEditData data) {
        if (data != null)
            send(ACTION_APPLY, data.itemId, data);
    }

    /** Drops the config entry, so the item falls back to its generated values. */
    public static void resetEntry(String itemId) {
        send(ACTION_RESET, itemId, null);
    }

    private static void send(int action, String itemId, FoodEditData data) {
        if (itemId == null || itemId.isBlank() || !available())
            return;

        #if PRE_CURRENT_MC_1_20_1
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        buffer.writeByte(action);
        buffer.writeUtf(itemId, 256);
        buffer.writeBoolean(data != null);
        if (data != null)
            data.write(buffer);

        NetworkManager.sendToServer(EDIT_ACTION, buffer);
        #elif MC_1_21_1
        NetworkManager.sendToServer(new FoodEditPayloads.Action(action, itemId, data));
        #endif
    }

    // ------------------------------------------------------------------ server to client

    private static void sendData(ServerPlayer player, FoodEditData data) {
        if (player == null || data == null)
            return;

        #if PRE_CURRENT_MC_1_20_1
        if (!NetworkManager.canPlayerReceive(player, EDIT_DATA))
            return;

        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        data.write(buffer);
        NetworkManager.sendToPlayer(player, EDIT_DATA, buffer);
        #elif MC_1_21_1
        if (!NetworkManager.canPlayerReceive(player, FoodEditPayloads.Data.TYPE))
            return;

        NetworkManager.sendToPlayer(player, new FoodEditPayloads.Data(data));
        #endif
    }

    // ------------------------------------------------------------------ server side

    /**
     * Runs on the server thread. Both gates are re-checked here and not merely on the client: the
     * mode can be revoked, or the permission lost, between the screen opening and Apply - and a
     * packet is a packet regardless of which client sent it.
     */
    private static void handle(ServerPlayer player, int action, String itemId, FoodEditData data) {
        if (player == null || SOLValheim.Config == null)
            return;

        if (!player.hasPermissions(2) || !FoodEditMode.isEditing(player)) {
            // no reply: a client that is not in edit mode has no editor open to answer
            SOLValheim.LOGGER.debug("[sol_valheim] Rejected a food edit from {} - not in edit mode",
                    player.getGameProfile().getName());
            return;
        }

        var item = RegistryHelper.getItem(itemId);
        if (item == null || !FoodConfigManager.isFoodLike(item)) {
            reply(player, "commands.sol_valheim.edit.not_food", itemId);
            return;
        }

        var key = RegistryHelper.getItemId(item);
        if (key == null)
            return;

        switch (action) {
            case ACTION_REQUEST -> {
                // nothing to persist, just hand over the inputs
            }
            case ACTION_APPLY -> {
                if (data == null)
                    return;

                SOLValheim.Config.common.foodConfigs.put(key.toString(), data.toFoodConfig());
                persist(player, key, "edited");
            }
            case ACTION_RESET -> {
                if (SOLValheim.Config.common.foodConfigs.remove(key.toString()) == null) {
                    // already generated - re-send anyway so the screen stops showing stale edits
                    break;
                }

                persist(player, key, "reset");
            }
            default -> {
                return;
            }
        }

        sendData(player, FoodEditData.capture(item));
    }

    /**
     * Writes the config out and re-resolves the whole table, exactly as {@code /solvalheim reload}
     * does. The full rebuild is not overkill: one dish's nutrition moves the balance model's pivot
     * for every other dish, so a partial update would leave the table internally inconsistent.
     */
    private static void persist(ServerPlayer player, ResourceLocation item, String what) {
        AutoConfig.getConfigHolder(ModConfig.class).save();
        FoodConfigManager.rebuild("food editor");

        var server = player.getServer();
        if (server != null) {
            SOLValheimNetwork.sendToAll(server.getPlayerList().getPlayers());
            SOLValheimNetwork.sendFlagsToAll(server.getPlayerList().getPlayers());
        }

        SOLValheim.LOGGER.info("[sol_valheim] {} {} food values for {}",
                player.getGameProfile().getName(), what, item);
    }

    private static void reply(ServerPlayer player, String key, Object argument) {
        player.displayClientMessage(Component.translatable(key, String.valueOf(argument)), false);
    }
}
