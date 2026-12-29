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
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;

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

    // Movable HUD pieces
    private static final int[] COLORS = {0xFF1ED760, 0xFF55CCFF, 0xFFFF5CA8, 0xFFFFAA33,
                                         0xFFB57CFF, 0xFFFF5C5C, 0xFFFFFFFF};
    private static class Hud {
        final String name;
        final int startX, startY;
        int x, y, color, w = 60, h = 16;
        float scale = 1;
        boolean on, background = true;

        Hud(String name, int x, int y, int color, boolean on) {
            this.name = name;
            this.x = startX = x;
            this.y = startY = y;
            this.color = color;
            this.on = on;
        }
    }
    private final Hud afkHud = new Hud("AFK status", 6, 6, 0, true);
    private final Hud spotifyHud = new Hud("Spotify", 6, 26, 0, true);
    private final Hud fpsHud = new Hud("FPS", 6, 82, 1, false);
    private final Hud coordsHud = new Hud("Coordinates", 6, 102, 3, false);
    private final Hud keysHud = new Hud("Keystrokes", 6, 122, 6, false);
    private final Hud[] huds = {afkHud, spotifyHud, fpsHud, coordsHud, keysHud};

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

        loadSettings();

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("afkmod", "status"),
                (graphics, delta) -> {
                    if (Minecraft.getInstance().screen instanceof Menu) return;
                    for (Hud hud : huds) if (hud.on) drawHud(graphics, hud);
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

    private void drawHud(GuiGraphics g, Hud hud) {
        g.pose().pushMatrix();
        g.pose().translate(hud.x, hud.y);
        g.pose().scale(hud.scale, hud.scale);
        var client = Minecraft.getInstance();
        int accent = COLORS[hud.color];
        if (hud == afkHud) {
            textHud(g, hud, enabled ? "AFK ON" : "AFK OFF", enabled ? accent : 0xFF9A9A9A);
        } else if (hud == fpsHud) {
            textHud(g, hud, client.getFps() + " FPS", accent);
        } else if (hud == coordsHud) {
            var pos = client.player == null ? null : client.player.blockPosition();
            textHud(g, hud, pos == null ? "XYZ -" :
                    "XYZ " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), accent);
        } else if (hud == keysHud) {
            hud.w = 56;
            hud.h = 50;
            key(g, hud, "W", 19, 0, 18, client.options.keyUp.isDown());
            key(g, hud, "A", 0, 17, 18, client.options.keyLeft.isDown());
            key(g, hud, "S", 19, 17, 18, client.options.keyDown.isDown());
            key(g, hud, "D", 38, 17, 18, client.options.keyRight.isDown());
            key(g, hud, "SPACE", 0, 34, 56, client.options.keyJump.isDown());
        } else {
            drawSpotify(g, hud);
        }
        g.pose().popMatrix();
    }

    private void textHud(GuiGraphics g, Hud hud, String text, int color) {
        var font = Minecraft.getInstance().font;
        hud.w = font.width(text) + 12;
        hud.h = 16;
        if (hud.background) card(g, 0, 0, hud.w, hud.h, 0xC0101014);
        g.drawString(font, text, 6, 4, color, !hud.background);
    }

    private void key(GuiGraphics g, Hud hud, String text, int x, int y, int w, boolean down) {
        if (hud.background || down) card(g, x, y, w, 16, down ? COLORS[hud.color] : 0xC0101014);
        g.drawCenteredString(Minecraft.getInstance().font, text, x + w / 2, y + 4,
                down ? 0xFF000000 : 0xFFFFFFFF);
    }

    private void drawSpotify(GuiGraphics g, Hud hud) {
        var font = Minecraft.getInstance().font;
        Track t = track;
        if (t == null) {
            textHud(g, hud, spotifyStatus, 0xFFB3B3B3);
            return;
        }
        hud.w = 180;
        hud.h = 52;
        if (hud.background) card(g, 0, 0, 180, 52, 0xC0101014);
        if (hasCover) {
            g.blit(RenderPipelines.GUI_TEXTURED, COVER, 5, 5, 0, 0, 42, 42, 42, 42);
        } else {
            card(g, 5, 5, 42, 42, 0xFF282828);
        }
        int left = 53;
        int width = 121;
        g.drawString(font, font.plainSubstrByWidth(t.title(), width), left, 6, 0xFFFFFFFF, false);
        g.drawString(font, font.plainSubstrByWidth(t.artist(), width), left, 17, 0xFFB3B3B3, false);

        long now = t.position();
        if (t.playing()) now += System.currentTimeMillis() - t.readAt();
        now = Math.max(0, Math.min(now, t.length()));
        int filled = t.length() > 0 ? (int) (width * now / t.length()) : 0;
        g.fill(left, 31, left + width, 33, 0xFF404040);
        g.fill(left, 31, left + filled, 33, COLORS[hud.color]);

        g.drawString(font, time(now / 1000), left, 38, 0xFFB3B3B3, false);
        String total = time(t.length() / 1000);
        g.drawString(font, total, left + width - font.width(total), 38, 0xFFB3B3B3, false);
    }

    private static Path settingsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("afkmod.properties");
    }

    private void saveSettings() {
        Properties p = new Properties();
        for (Hud h : huds) {
            p.setProperty(h.name, h.x + "," + h.y + "," + h.color + "," + h.scale
                    + "," + h.on + "," + h.background);
        }
        p.setProperty("autoRejoin", String.valueOf(autoRejoin));
        try (var out = Files.newOutputStream(settingsFile())) {
            p.store(out, "AFK Mod");
        } catch (Exception ignored) {
            // settings just won't be remembered
        }
    }

    private void loadSettings() {
        Properties p = new Properties();
        try (var in = Files.newInputStream(settingsFile())) {
            p.load(in);
            autoRejoin = Boolean.parseBoolean(p.getProperty("autoRejoin", "true"));
            for (Hud h : huds) {
                String[] v = p.getProperty(h.name, "").split(",");
                if (v.length != 6) continue;
                h.x = Integer.parseInt(v[0]);
                h.y = Integer.parseInt(v[1]);
                h.color = Math.floorMod(Integer.parseInt(v[2]), COLORS.length);
                h.scale = Float.parseFloat(v[3]);
                h.on = Boolean.parseBoolean(v[4]);
                h.background = Boolean.parseBoolean(v[5]);
            }
        } catch (Exception ignored) {
            // first run: use the defaults
        }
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

    // Left click: toggle or drag. Right click: customise.
    private class Menu extends Screen {
        private Hud selected;   // has its settings box open
        private Hud dragging;
        private int grabX, grabY;

        Menu() {
            super(Component.literal("AFK Mod"));
        }

        private int panelX() { return width / 2 - 75; }
        private int panelY() { return Math.max(4, height / 2 - 90); }
        private int boxX() { return Math.min(panelX() + 156, width - 104); }

        private void row(GuiGraphics g, int x, int y, int w, String text, String value,
                         int color, int mouseX, int mouseY) {
            card(g, x, y, w, 18, inside(mouseX, mouseY, x, y, w, 18) ? 0xFF2A2A32 : 0xFF1C1C22);
            g.drawString(font, text, x + 6, y + 5, 0xFFEDEDED, false);
            g.drawString(font, value, x + w - 6 - font.width(value), y + 5, color, false);
        }

        private boolean inside(double mx, double my, int x, int y, int w, int h) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
            super.render(g, mouseX, mouseY, delta);
            for (Hud hud : huds) if (hud.on) drawHud(g, hud);

            int x = panelX(), y = panelY();
            card(g, x, y, 150, 180, 0xF0121216);
            g.drawCenteredString(font, title, x + 75, y + 7, 0xFFFFFFFF);
            for (int i = 0; i < 2 + huds.length; i++) {
                String name = i == 0 ? "AFK mode" : i == 1 ? "Auto rejoin" : huds[i - 2].name;
                boolean on = i == 0 ? enabled : i == 1 ? autoRejoin : huds[i - 2].on;
                row(g, x + 5, y + 21 + i * 20, 140, name, on ? "ON" : "OFF",
                        on ? 0xFF1ED760 : 0xFF8A8A92, mouseX, mouseY);
            }
            g.drawCenteredString(font, "Drag to move, right click to edit",
                    width / 2, Math.min(height - 10, y + 184), 0xFFB3B3B3);

            if (selected != null) {
                int bx = boxX();
                card(g, bx, y, 100, 106, 0xF0121216);
                g.drawCenteredString(font, selected.name, bx + 50, y + 7, COLORS[selected.color]);
                row(g, bx + 4, y + 21, 92, "Colour", "■", COLORS[selected.color], mouseX, mouseY);
                row(g, bx + 4, y + 41, 92, "Size", Math.round(selected.scale * 100) + "%",
                        0xFFFFFFFF, mouseX, mouseY);
                row(g, bx + 4, y + 61, 92, "Background", selected.background ? "ON" : "OFF",
                        0xFFFFFFFF, mouseX, mouseY);
                row(g, bx + 4, y + 81, 92, "Reset", "", 0xFFFFFFFF, mouseX, mouseY);
            }
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            double mx = event.x(), my = event.y();
            boolean right = event.button() == 1;
            int x = panelX(), y = panelY();

            if (selected != null && inside(mx, my, boxX(), y, 100, 106)) {
                if (inside(mx, my, boxX(), y + 21, 100, 20)) {
                    selected.color = (selected.color + 1) % COLORS.length;
                } else if (inside(mx, my, boxX(), y + 41, 100, 20)) {
                    // left click: bigger, right click: smaller
                    selected.scale = Math.max(0.5f, Math.min(2f, selected.scale + (right ? -0.25f : 0.25f)));
                } else if (inside(mx, my, boxX(), y + 61, 100, 20)) {
                    selected.background = !selected.background;
                } else if (inside(mx, my, boxX(), y + 81, 100, 20)) {
                    selected.x = selected.startX;
                    selected.y = selected.startY;
                    selected.scale = 1;
                    selected.background = true;
                }
                return true;
            }

            if (inside(mx, my, x, y, 150, 180)) {
                for (int i = 0; i < 2 + huds.length; i++) {
                    if (!inside(mx, my, x + 5, y + 21 + i * 20, 140, 18)) continue;
                    if (i >= 2 && right) selected = huds[i - 2];
                    else if (i >= 2) huds[i - 2].on = !huds[i - 2].on;
                    else if (i == 0) toggleAfk();
                    else autoRejoin = !autoRejoin;
                }
                return true;
            }

            for (int i = huds.length - 1; i >= 0; i--) {
                Hud hud = huds[i];
                if (hud.on && inside(mx, my, hud.x, hud.y,
                        (int) (hud.w * hud.scale), (int) (hud.h * hud.scale))) {
                    if (right) {
                        selected = hud;
                    } else {
                        dragging = hud;
                        grabX = (int) mx - hud.x;
                        grabY = (int) my - hud.y;
                    }
                    return true;
                }
            }
            selected = null;
            return true;
        }

        @Override
        public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
            if (dragging == null) return false;
            int maxX = Math.max(0, width - (int) (dragging.w * dragging.scale));
            int maxY = Math.max(0, height - (int) (dragging.h * dragging.scale));
            dragging.x = Math.max(0, Math.min(maxX, (int) event.x() - grabX));
            dragging.y = Math.max(0, Math.min(maxY, (int) event.y() - grabY));
            return true;
        }

        @Override
        public boolean mouseReleased(MouseButtonEvent event) {
            dragging = null;
            return true;
        }

        @Override
        public void removed() {
            saveSettings();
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
