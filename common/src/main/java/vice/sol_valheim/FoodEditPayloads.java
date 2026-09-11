package vice.sol_valheim;

#if MC_1_21_1
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * The two typed payloads the in-game food editor needs on 1.20.5+, where vanilla networking stopped
 * taking raw buffers. Both delegate their bytes to {@link FoodEditData}, which is also what the
 * raw-buffer transport on the older targets writes - one wire format, two envelopes.
 */
public final class FoodEditPayloads
{
    private FoodEditPayloads() {}

    /** Server to client: here are {@code data.itemId}'s raw inputs, edit away. */
    public record Data(FoodEditData data) implements CustomPacketPayload
    {
        public static final Type<Data> TYPE =
                new Type<>(vice.sol_valheim.utils.RegistryHelper.of(SOLValheim.MOD_ID, "food_edit_data"));

        public static final StreamCodec<RegistryFriendlyByteBuf, Data> CODEC =
                StreamCodec.of((buffer, payload) -> payload.data().write(buffer),
                        buffer -> new Data(FoodEditData.read(buffer)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /**
     * Client to server: request an item's values, write them back, or drop the entry entirely.
     * {@code data} travels only with {@link FoodEditNetwork#ACTION_APPLY} - the other two actions
     * need nothing but the id, and sending a full record for them would invite the server to trust
     * numbers nobody edited.
     */
    public record Action(int action, String itemId, FoodEditData data) implements CustomPacketPayload
    {
        public static final Type<Action> TYPE =
                new Type<>(vice.sol_valheim.utils.RegistryHelper.of(SOLValheim.MOD_ID, "food_edit_action"));

        public static final StreamCodec<RegistryFriendlyByteBuf, Action> CODEC =
                StreamCodec.of(Action::encode, Action::decode);

        private static void encode(RegistryFriendlyByteBuf buffer, Action payload) {
            buffer.writeByte(payload.action());
            buffer.writeUtf(payload.itemId() == null ? "" : payload.itemId(), 256);
            buffer.writeBoolean(payload.data() != null);
            if (payload.data() != null)
                payload.data().write(buffer);
        }

        private static Action decode(RegistryFriendlyByteBuf buffer) {
            var action = buffer.readByte();
            var itemId = buffer.readUtf(256);
            var data = buffer.readBoolean() ? FoodEditData.read(buffer) : null;
            return new Action(action, itemId, data);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
#endif
