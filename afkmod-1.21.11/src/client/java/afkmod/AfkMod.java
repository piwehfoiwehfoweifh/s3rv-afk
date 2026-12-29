package afkmod;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Items;
import org.lwjgl.glfw.GLFW;

public class AfkMod implements ClientModInitializer {
    private static final int ACTION_TICKS = 30 * 20;    // move every 30 seconds
    private static final int REJOIN_TICKS = 10 * 20;    // rejoin after 10 seconds

    private boolean enabled = false;
    private ServerData lastServer;
    private int actionTimer = 0;
    private int rejoinTimer = 0;
    private int hubTimer = 0;
    private int afkTimer = 0;           // counts down to /afk after picking Survival
    private boolean afkSent = false;    // stop moving once /afk has been run

    @Override
    public void onInitializeClient() {
        KeyMapping toggle = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.afkmod.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K,
                KeyMapping.Category.MISC));

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("afkmod", "status"),
                (graphics, delta) -> graphics.drawString(Minecraft.getInstance().font,
                        enabled ? "AFK: ON" : "AFK: OFF", 6, 6,
                        enabled ? 0xFF55FF55 : 0xFFFF5555, true));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggle.consumeClick()) {
                enabled = !enabled;
                actionTimer = 0;
                afkTimer = 0;
                afkSent = false;
            }

            if (client.getCurrentServer() != null && client.player != null) {
                lastServer = client.getCurrentServer();
            }

            if (!enabled) return;

            if (client.screen instanceof DisconnectedScreen && lastServer != null) {
                afkTimer = 0;
                afkSent = false;
                if (++rejoinTimer >= REJOIN_TICKS) {
                    rejoinTimer = 0;
                    ConnectScreen.startConnecting(new TitleScreen(), client,
                            ServerAddress.parseString(lastServer.ip), lastServer, false, null);
                }
                return;
            }
            rejoinTimer = 0;

            if (handleHub(client)) return;

            if (afkTimer > 0) {
                // wait until Survival has loaded, then run /afk once
                if (client.player != null && client.screen == null && --afkTimer == 0) {
                    client.player.connection.sendCommand("afk");
                    afkSent = true;
                }
                return;
            }
            if (afkSent) return;

            if (client.player != null && ++actionTimer >= ACTION_TICKS) {
                actionTimer = 0;
                client.player.setYRot(client.player.getYRot() + 45);
                client.player.swing(InteractionHand.MAIN_HAND);
                if (client.player.onGround()) client.player.jumpFromGround();
            }
        });
    }

    // In the hub: right click the compass, then click the item named "Survival".
    private boolean handleHub(Minecraft client) {
        if (client.player == null || client.gameMode == null) return false;

        // The compass menu is open
        if (client.screen instanceof AbstractContainerScreen<?> screen
                && !(client.screen instanceof InventoryScreen)) {
            for (Slot slot : screen.getMenu().slots) {
                if (slot.container == client.player.getInventory()) continue;
                String name = slot.getItem().getHoverName().getString().toLowerCase();
                if (name.contains("survival")) {
                    if (++hubTimer >= 20) {
                        hubTimer = 0;
                        client.gameMode.handleInventoryMouseClick(screen.getMenu().containerId,
                                slot.index, 0, ClickType.PICKUP, client.player);
                        afkTimer = 10 * 20;
                        afkSent = false;
                    }
                    return true;
                }
            }
            return false;
        }

        if (client.screen != null) return false;

        // Look for the compass in the hotbar
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getItem(i).is(Items.COMPASS)) {
                if (++hubTimer >= 5 * 20) {
                    hubTimer = 0;
                    client.player.getInventory().setSelectedSlot(i);
                    client.gameMode.useItem(client.player, InteractionHand.MAIN_HAND);
                }
                return true;
            }
        }
        hubTimer = 0;
        return false;
    }
}
