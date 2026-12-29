package afkmod;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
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

import java.nio.charset.StandardCharsets;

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

    // Menu settings
    private boolean autoRejoin = true;
    private boolean showAfkHud = true;
    private volatile boolean showSpotify = true;
    private volatile String song = "Spotify: not playing";

    @Override
    public void onInitializeClient() {
        KeyMapping toggle = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.afkmod.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K,
                KeyMapping.Category.MISC));

        KeyMapping menu = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "Open AFK Menu", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT,
                KeyMapping.Category.MISC));

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("afkmod", "status"),
                (graphics, delta) -> {
                    int y = 6;
                    if (showAfkHud) {
                        drawBox(graphics, enabled ? "AFK: ON" : "AFK: OFF", y,
                                enabled ? 0xFF55FF55 : 0xFFFF5555);
                        y += 16;
                    }
                    if (showSpotify) drawBox(graphics, song, y, 0xFF1DB954);
                });

        startSpotifyThread();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggle.consumeClick()) toggleAfk();
            while (menu.consumeClick()) client.setScreen(new Menu());

            if (client.getCurrentServer() != null && client.player != null) {
                lastServer = client.getCurrentServer();
            }

            if (!enabled) return;

            if (autoRejoin && client.screen instanceof DisconnectedScreen && lastServer != null) {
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

    private void toggleAfk() {
        enabled = !enabled;
        actionTimer = 0;
        afkTimer = 0;
        afkSent = false;
    }

    private static void drawBox(GuiGraphics graphics, String text, int y, int color) {
        var font = Minecraft.getInstance().font;
        graphics.fill(4, y - 3, 10 + font.width(text), y + 11, 0x90000000);
        graphics.drawString(font, text, 7, y, color, true);
    }

    // Reads the song from the Spotify desktop app's window title (Windows only).
    private void startSpotifyThread() {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            song = "Spotify: Windows only";
            return;
        }
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    if (showSpotify) song = readSong();
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    song = "Spotify: unavailable";
                }
            }
        }, "afkmod-spotify");
        thread.setDaemon(true);
        thread.start();
    }

    private static String readSong() throws Exception {
        Process process = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                "[Console]::OutputEncoding=[Text.Encoding]::UTF8; "
                + "Get-Process Spotify -ErrorAction SilentlyContinue | "
                + "ForEach-Object { $_.MainWindowTitle }").start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        for (String line : output.split("\\R")) {
            // While a song plays the title looks like "Artist - Song"
            if (line.contains(" - ")) return "\u266B " + line.trim();
        }
        return "Spotify: not playing";
    }

    private static String label(String name, boolean on) {
        return name + ": " + (on ? "ON" : "OFF");
    }

    private class Menu extends Screen {
        Menu() {
            super(Component.literal("AFK Mod"));
        }

        @Override
        protected void init() {
            addToggle(0, label("AFK mode", enabled), () -> toggleAfk());
            addToggle(1, label("Auto rejoin", autoRejoin), () -> autoRejoin = !autoRejoin);
            addToggle(2, label("AFK HUD", showAfkHud), () -> showAfkHud = !showAfkHud);
            addToggle(3, label("Spotify HUD", showSpotify), () -> showSpotify = !showSpotify);
            addToggle(4, "Close", () -> onClose());
        }

        private void addToggle(int row, String text, Runnable action) {
            addRenderableWidget(Button.builder(Component.literal(text), button -> {
                action.run();
                if (minecraft.screen == this) rebuildWidgets();
            }).bounds(width / 2 - 75, height / 2 - 60 + row * 24, 150, 20).build());
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
            super.render(graphics, mouseX, mouseY, delta);
            graphics.drawCenteredString(font, title, width / 2, height / 2 - 78, 0xFF55FF55);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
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
