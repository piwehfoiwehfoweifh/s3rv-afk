package afkmod;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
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

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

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

    // Spotify state, filled in by the background thread
    private record Track(String title, String artist, long position, long length,
                         boolean playing, long readAt) {}
    private static final Identifier COVER = Identifier.fromNamespaceAndPath("afkmod", "cover");
    private volatile Track track;
    private volatile byte[] newCover;   // PNG waiting to be loaded, empty = no cover
    private boolean hasCover = false;
    private volatile String spotifyStatus = "Spotify: not playing";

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
                        var font = Minecraft.getInstance().font;
                        String text = enabled ? "AFK ON" : "AFK OFF";
                        card(graphics, 6, y, font.width(text) + 22, 16, 0xC0101014);
                        card(graphics, 11, y + 5, 6, 6, enabled ? 0xFF1ED760 : 0xFFFF5C5C);
                        graphics.drawString(font, text, 22, y + 4, 0xFFFFFFFF, false);
                        y += 20;
                    }
                    if (showSpotify) drawSpotify(graphics, 6, y);
                });

        startSpotifyThread();

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            loadCover(client);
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

    // A rectangle with softened corners
    private static void card(GuiGraphics g, int x, int y, int w, int h, int color) {
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
        g.fill(x, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
    }

    private static String time(long seconds) {
        return (seconds / 60) + ":" + String.format("%02d", seconds % 60);
    }

    private void drawSpotify(GuiGraphics g, int x, int y) {
        var font = Minecraft.getInstance().font;
        Track t = track;
        if (t == null) {
            card(g, x, y, font.width(spotifyStatus) + 12, 16, 0xC0101014);
            g.drawString(font, spotifyStatus, x + 6, y + 4, 0xFFB3B3B3, false);
            return;
        }
        card(g, x, y, 180, 52, 0xC0101014);
        if (hasCover) {
            g.blit(RenderPipelines.GUI_TEXTURED, COVER, x + 5, y + 5, 0, 0, 42, 42, 42, 42);
        } else {
            card(g, x + 5, y + 5, 42, 42, 0xFF282828);
        }
        int left = x + 53;
        int width = 121;
        g.drawString(font, font.plainSubstrByWidth(t.title(), width), left, y + 6, 0xFFFFFFFF, false);
        g.drawString(font, font.plainSubstrByWidth(t.artist(), width), left, y + 17, 0xFFB3B3B3, false);

        long now = t.position();
        if (t.playing()) now += System.currentTimeMillis() - t.readAt();
        now = Math.max(0, Math.min(now, t.length()));
        int filled = t.length() > 0 ? (int) (width * now / t.length()) : 0;
        g.fill(left, y + 31, left + width, y + 33, 0xFF404040);
        g.fill(left, y + 31, left + filled, y + 33, 0xFF1ED760);

        g.drawString(font, time(now / 1000), left, y + 38, 0xFFB3B3B3, false);
        String total = time(t.length() / 1000);
        g.drawString(font, total, left + width - font.width(total), y + 38, 0xFFB3B3B3, false);
    }

    private void loadCover(Minecraft client) {
        byte[] png = newCover;
        if (png == null) return;
        newCover = null;
        hasCover = false;
        if (png.length == 0) return;
        try {
            NativeImage image = NativeImage.read(png);
            client.getTextureManager().register(COVER, new DynamicTexture(() -> "afkmod cover", image));
            hasCover = true;
        } catch (Exception ignored) {
            // keep the blank square
        }
    }

    // Asks Windows what Spotify is playing, once a second.
    private static final String SCRIPT = """
        param([int]$gamePid)
        [Console]::OutputEncoding = [Text.Encoding]::UTF8
        Add-Type -AssemblyName System.Runtime.WindowsRuntime, System.Drawing
        $null = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager,Windows.Media.Control,ContentType=WindowsRuntime]
        $null = [Windows.Storage.Streams.IRandomAccessStreamWithContentType,Windows.Storage.Streams,ContentType=WindowsRuntime]
        $asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
            $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
            $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]
        function Await($op, $type) {
            $task = $asTask.MakeGenericMethod($type).Invoke($null, @($op))
            $null = $task.Wait(3000)
            $task.Result
        }
        function B64($text) { [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes([string]$text)) }
        $manager = Await ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager]::RequestAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager])
        $lastArt = ''
        while (Get-Process -Id $gamePid -ErrorAction SilentlyContinue) {
            try {
                $s = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -like '*Spotify*' } | Select-Object -First 1
                if ($s) {
                    $m = Await ($s.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
                    $line = $s.GetTimelineProperties()
                    $playing = [string]$s.GetPlaybackInfo().PlaybackStatus -eq 'Playing'
                    $pos = $line.Position.TotalMilliseconds
                    if ($playing) { $pos += ([DateTimeOffset]::Now - $line.LastUpdatedTime).TotalMilliseconds }
                    $art = ''
                    try {
                        if ($m.Thumbnail) {
                            $ras = Await ($m.Thumbnail.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])
                            $stream = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($ras)
                            $img = [System.Drawing.Image]::FromStream($stream)
                            $small = New-Object System.Drawing.Bitmap $img, 42, 42
                            $out = New-Object System.IO.MemoryStream
                            $small.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
                            $art = [Convert]::ToBase64String($out.ToArray())
                            $small.Dispose(); $img.Dispose(); $stream.Dispose()
                        }
                    } catch {}
                    $send = '='
                    if ($art -ne $lastArt) { $send = $art; $lastArt = $art }
                    [Console]::WriteLine("$(B64 $m.Title)|$(B64 $m.Artist)|$([long]$pos)|$([long]$line.EndTime.TotalMilliseconds)|$([int]$playing)|$send")
                } else {
                    $lastArt = ''
                    [Console]::WriteLine('none')
                }
            } catch {
                [Console]::WriteLine('none')
            }
            Start-Sleep -Seconds 1
        }
        """;

    private static String decode(String text) {
        return new String(Base64.getDecoder().decode(text), StandardCharsets.UTF_8);
    }

    private void startSpotifyThread() {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            spotifyStatus = "Spotify: Windows only";
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                Path script = Files.createTempFile("afkmod-spotify", ".ps1");
                script.toFile().deleteOnExit();
                Files.writeString(script, SCRIPT);
                Process process = new ProcessBuilder("powershell", "-NoProfile",
                        "-ExecutionPolicy", "Bypass", "-File", script.toString(),
                        String.valueOf(ProcessHandle.current().pid()))
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] part = line.split("[|]", -1);
                        if (part.length != 6) {
                            track = null;
                            continue;
                        }
                        track = new Track(decode(part[0]), decode(part[1]), Long.parseLong(part[2]),
                                Long.parseLong(part[3]), part[4].equals("1"), System.currentTimeMillis());
                        if (!part[5].equals("=")) newCover = Base64.getDecoder().decode(part[5]);
                    }
                }
            } catch (Exception ignored) {
                // fall through to the message below
            }
            track = null;
            spotifyStatus = "Spotify: unavailable";
        }, "afkmod-spotify");
        thread.setDaemon(true);
        thread.start();
    }

    private class Menu extends Screen {
        private static final String[] NAMES = {"AFK mode", "Auto rejoin", "AFK HUD", "Spotify HUD"};
        private final float[] knob = new float[NAMES.length];
        private long lastFrame = System.currentTimeMillis();
        private float open = 0;

        Menu() {
            super(Component.literal("AFK Mod"));
            for (int i = 0; i < knob.length; i++) knob[i] = value(i) ? 1 : 0;
        }

        private boolean value(int row) {
            return switch (row) {
                case 0 -> enabled;
                case 1 -> autoRejoin;
                case 2 -> showAfkHud;
                default -> showSpotify;
            };
        }

        private int panelX() { return width / 2 - 90; }
        private int panelY() { return height / 2 - 70; }
        private int rowY(int row) { return panelY() + 30 + row * 26; }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
            super.render(g, mouseX, mouseY, delta);
            long now = System.currentTimeMillis();
            float step = Math.min(1f, (now - lastFrame) / 80f);
            lastFrame = now;
            open += (1 - open) * step;

            int x = panelX();
            int slide = Math.round((1 - open) * 12);
            card(g, x, panelY() + slide, 180, 140, 0xF0121216);
            g.drawCenteredString(font, title, width / 2, panelY() + 11 + slide, 0xFFFFFFFF);

            for (int i = 0; i < NAMES.length; i++) {
                int y = rowY(i) + slide;
                boolean hover = mouseX >= x + 8 && mouseX < x + 172 && mouseY >= y && mouseY < y + 22;
                card(g, x + 8, y, 164, 22, hover ? 0xFF2A2A32 : 0xFF1C1C22);
                g.drawString(font, NAMES[i], x + 16, y + 7, 0xFFEDEDED, false);
                knob[i] += ((value(i) ? 1 : 0) - knob[i]) * step;
                card(g, x + 140, y + 5, 24, 12, value(i) ? 0xFF1ED760 : 0xFF4A4A52);
                card(g, x + 142 + Math.round(knob[i] * 12), y + 7, 8, 8, 0xFFFFFFFF);
            }
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            int x = panelX();
            for (int i = 0; i < NAMES.length; i++) {
                if (event.button() == 0 && event.x() >= x + 8 && event.x() < x + 172
                        && event.y() >= rowY(i) && event.y() < rowY(i) + 22) {
                    switch (i) {
                        case 0 -> toggleAfk();
                        case 1 -> autoRejoin = !autoRejoin;
                        case 2 -> showAfkHud = !showAfkHud;
                        default -> showSpotify = !showSpotify;
                    }
                    return true;
                }
            }
            return super.mouseClicked(event, doubleClick);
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
