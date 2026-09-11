package vice.sol_valheim;

import dev.architectury.event.EventResult;
import dev.architectury.event.events.client.ClientRawInputEvent;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;
import vice.sol_valheim.utils.RegistryHelper;

/**
 * Turns a right-click on a dish in a recipe viewer into an editor for that dish.
 * <p>
 * There is no viewer API behind this, and deliberately so. REI, JEI and EMI all build their entry
 * tooltips by calling {@code ItemStack#getTooltipLines}, which is where this mod already adds its
 * hearts-and-minutes lines - so {@link SOLValheim#addTooltip} is a hook into all three at once, and
 * into vanilla's own slots besides. Whatever the viewer just described is what the cursor is over.
 * <p>
 * The guards below are what make that inference safe. REI also builds tooltips off the render thread
 * while indexing its search box, and a match there would open an editor for whatever item the search
 * happened to be chewing on - hence the thread check, and hence the position and age checks, which
 * demand that the tooltip was built for this cursor, this frame. The editor still shows the item's
 * icon, name and id at the top, so the worst surviving failure is a visibly wrong item before
 * anything is applied, never a silent edit of the wrong dish.
 */
public final class FoodEditClient
{
    /** Scaled pixels the cursor may have travelled between the tooltip and the click. */
    private static final double HOVER_SLOP = 6.0;
    /** Milliseconds a hover record stays usable. Two frames at a bad frame rate. */
    private static final long HOVER_FRESHNESS = 500L;

    private static ItemStack hovered;
    private static double hoveredX;
    private static double hoveredY;
    private static long hoveredAt;

    /** The screen the click came from, restored when the editor closes. */
    private static Screen parent;

    private FoodEditClient() {}

    public static void init() {
        // the raw event and not ClientScreenInputEvent: the screen level one is fired from the head of
        // Screen#mouseClicked, where REI's overlay is also listening, and whichever handler was
        // registered first gets to interrupt the other. This one is fired from MouseHandler#onPress,
        // before a screen is handed the click at all, so there is nothing to race.
        ClientRawInputEvent.MOUSE_CLICKED_PRE.register(FoodEditClient::onMouseClicked);
    }

    /**
     * Called from {@link SOLValheim#addTooltip} for every food tooltip. Cheap on purpose - this runs
     * once a frame for the hovered entry, and does nothing at all outside edit mode.
     */
    public static void noteHovered(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !SOLValheimClient.foodEditMode())
            return;

        var client = Minecraft.getInstance();
        // a tooltip built off the render thread belongs to REI's search index, not to the cursor
        if (!client.isSameThread() || client.screen == null)
            return;

        var window = client.getWindow();
        if (window.getScreenWidth() <= 0 || window.getScreenHeight() <= 0)
            return;

        hovered = stack.copy();
        hoveredX = client.mouseHandler.xpos() * window.getGuiScaledWidth() / window.getScreenWidth();
        hoveredY = client.mouseHandler.ypos() * window.getGuiScaledHeight() / window.getScreenHeight();
        hoveredAt = Util.getMillis();
    }

    public static void clearHovered() {
        hovered = null;
        hoveredAt = 0L;
    }

    /**
     * The stack whose tooltip was last built, if it was built for where the cursor is now and recently
     * enough to be this frame's.
     */
    private static ItemStack hovered(Minecraft client) {
        if (hovered == null || Util.getMillis() - hoveredAt > HOVER_FRESHNESS)
            return null;

        var window = client.getWindow();
        if (window.getScreenWidth() <= 0 || window.getScreenHeight() <= 0)
            return null;

        var mouseX = client.mouseHandler.xpos() * window.getGuiScaledWidth() / window.getScreenWidth();
        var mouseY = client.mouseHandler.ypos() * window.getGuiScaledHeight() / window.getScreenHeight();
        if (Math.abs(mouseX - hoveredX) > HOVER_SLOP || Math.abs(mouseY - hoveredY) > HOVER_SLOP)
            return null;

        return hovered;
    }

    private static EventResult onMouseClicked(Minecraft client, int button, int action, int modifiers) {
        if (button != GLFW.GLFW_MOUSE_BUTTON_RIGHT || action != GLFW.GLFW_PRESS || !SOLValheimClient.foodEditMode())
            return EventResult.pass();

        var screen = client.screen;
        // no screen means no viewer, and inside the editor a right click is the editor's own business
        if (screen == null || screen instanceof FoodEditScreen)
            return EventResult.pass();

        var stack = hovered(client);
        if (stack == null)
            return EventResult.pass();

        var id = RegistryHelper.getItemId(stack.getItem());
        if (id == null)
            return EventResult.pass();

        parent = screen;
        clearHovered();
        FoodEditNetwork.requestEdit(id.toString());

        // swallow the press so the viewer never sees it - an interrupt here cancels MouseHandler#onPress
        return EventResult.interruptTrue();
    }

    /**
     * The server answered with a dish's raw inputs. Refreshes an open editor, or opens one - but
     * only while the player is still on the screen they clicked from, so a reply that arrives after
     * the inventory was closed is dropped rather than yanking a screen back up.
     */
    public static void acceptData(FoodEditData data) {
        if (data == null)
            return;

        var client = Minecraft.getInstance();
        if (client.screen instanceof FoodEditScreen editor) {
            editor.accept(data);
            return;
        }

        if (parent == null || client.screen != parent)
            return;

        client.setScreen(new FoodEditScreen(data, parent));
        parent = null;
    }

    /** Edit mode was taken away; an open editor has nothing left to do. */
    public static void onEditModeRevoked() {
        clearHovered();
        parent = null;

        var client = Minecraft.getInstance();
        if (client.screen instanceof FoodEditScreen editor)
            editor.onClose();
    }
}
