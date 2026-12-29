package afkmod;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.world.item.ItemStack;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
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
            this.color = COLORS[color];
            this.on = on;
        }
    }
    private final Hud afkHud = new Hud("AFK status", 6, 6, 0, true);
    private final Hud spotifyHud = new Hud("Spotify", 6, 26, 0, true);
    private final Hud fpsHud = new Hud("FPS", 6, 82, 1, false);
    private final Hud coordsHud = new Hud("Coordinates", 6, 102, 3, false);
    private final Hud keysHud = new Hud("Keystrokes", 6, 122, 6, false);
    private final Hud invHud = new Hud("Inventory HUD", 6, 176, 4, false);
    private final Hud crossHud = new Hud("Crosshair", 0, 0, 6, false);
    private final Hud themeHud = new Hud("Click GUI", 0, 0, 4, true);
    private final Hud[] huds = {afkHud, spotifyHud, fpsHud, coordsHud, keysHud, invHud,
                                crossHud, themeHud};

    // On/off switches that are not HUD pieces
    private boolean hudOn = true;
    private boolean spotifyStarted = false;
    private boolean weatherNotifier, jumpCircles, fpsBooster;
    private boolean wasRaining, wasThundering, wasOnGround = true;
    private CloudStatus oldClouds;
    private boolean oldShadows;

    private boolean movable(Hud hud) {
        return hud != crossHud && hud != themeHud;
    }

    // Spotify state, filled in by the background thread
    private record Track(String title, String artist, long position, long length,
                         boolean playing, long readAt) {}
    private static final Identifier COVER = Identifier.fromNamespaceAndPath("afkmod", "cover");
    private volatile Track track;
    private volatile byte[] newCover;   // PNG waiting to be loaded, empty = no cover
    private boolean hasCover = false;
    private NativeImage coverSource;    // full quality copy
    private int coverSize = 0;          // size of the texture currently on screen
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
                    if (!hudOn) return;
                    for (Hud hud : huds) if (hud.on && movable(hud)) drawHud(graphics, hud);
                });

        // Swap the normal crosshair for ours when Custom Crosshair is on
        HudElementRegistry.replaceElement(VanillaHudElements.CROSSHAIR, vanilla ->
                (graphics, delta) -> {
                    if (!crossHud.on) {
                        vanilla.render(graphics, delta);
                        return;
                    }
                    var client = Minecraft.getInstance();
                    if (!client.options.getCameraType().isFirstPerson()) return;
                    int x = graphics.guiWidth() / 2;
                    int y = graphics.guiHeight() / 2;
                    int len = Math.round(5 * crossHud.scale);
                    graphics.fill(x - len - 1, y, x - 1, y + 1, crossHud.color);
                    graphics.fill(x + 2, y, x + len + 2, y + 1, crossHud.color);
                    graphics.fill(x, y - len - 1, x + 1, y - 1, crossHud.color);
                    graphics.fill(x, y + 2, x + 1, y + len + 2, crossHud.color);
                });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            loadCover(client);
            tickVisuals(client);
            if (!spotifyStarted && hudOn && spotifyHud.on) {
                spotifyStarted = true;
                startSpotifyThread();
            }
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
        int accent = hud.color;
        if (hud == afkHud) {
            textHud(g, hud, enabled ? "AFK ON" : "AFK OFF", enabled ? accent : 0xFF9A9A9A);
        } else if (hud == fpsHud) {
            textHud(g, hud, client.getFps() + " FPS", accent);
        } else if (hud == coordsHud) {
            var pos = client.player == null ? null : client.player.blockPosition();
            textHud(g, hud, pos == null ? "XYZ -" :
                    "XYZ " + pos.getX() + " " + pos.getY() + " " + pos.getZ(), accent);
        } else if (hud == invHud) {
            hud.w = 166;
            hud.h = 58;
            if (hud.background) card(g, 0, 0, hud.w, hud.h, 0xC0101014);
            g.fill(2, 0, hud.w - 2, 1, hud.color);
            if (client.player != null) {
                for (int i = 0; i < 27; i++) {
                    ItemStack stack = client.player.getInventory().getItem(9 + i);
                    int ix = 3 + (i % 9) * 18, iy = 3 + (i / 9) * 18;
                    g.renderItem(stack, ix, iy);
                    g.renderItemDecorations(client.font, stack, ix, iy);
                }
            }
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
        if (hud.background || down) card(g, x, y, w, 16, down ? hud.color : 0xC0101014);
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
            int size = Math.max(1, (int) Math.round(
                    42 * hud.scale * Minecraft.getInstance().getWindow().getGuiScale()));
            fitCover(size);
            g.blit(RenderPipelines.GUI_TEXTURED, COVER, 5, 5, 0, 0, 42, 42, size, size, size, size);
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
        g.fill(left, 31, left + filled, 33, hud.color);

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
        p.setProperty("hudOn", String.valueOf(hudOn));
        p.setProperty("weather", String.valueOf(weatherNotifier));
        p.setProperty("jumpCircles", String.valueOf(jumpCircles));
        try (var out = Files.newOutputStream(settingsFile())) {
            p.store(out, "s3rv1v3r's AFK");
        } catch (Exception ignored) {
            // settings just won't be remembered
        }
    }

    private void loadSettings() {
        Properties p = new Properties();
        try (var in = Files.newInputStream(settingsFile())) {
            p.load(in);
            autoRejoin = Boolean.parseBoolean(p.getProperty("autoRejoin", "true"));
            hudOn = Boolean.parseBoolean(p.getProperty("hudOn", "true"));
            weatherNotifier = Boolean.parseBoolean(p.getProperty("weather"));
            jumpCircles = Boolean.parseBoolean(p.getProperty("jumpCircles"));
            for (Hud h : huds) {
                String[] v = p.getProperty(h.name, "").split(",");
                if (v.length != 6) continue;
                h.x = Integer.parseInt(v[0]);
                h.y = Integer.parseInt(v[1]);
                int saved = Integer.parseInt(v[2]);
                // older versions saved a number from 0 to 6
                h.color = saved >= 0 && saved < COLORS.length ? COLORS[saved] : saved | 0xFF000000;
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
        coverSize = 0;
        if (coverSource != null) coverSource.close();
        coverSource = null;
        if (png.length == 0) return;
        try {
            coverSource = NativeImage.read(png);
            hasCover = true;
        } catch (Exception ignored) {
            // keep the blank square
        }
    }

    // Shrinks the cover to exactly the number of screen pixels it covers, so it stays sharp
    private void fitCover(int size) {
        if (size == coverSize) return;
        int w = coverSource.getWidth(), h = coverSource.getHeight();
        NativeImage image = new NativeImage(size, size, false);
        for (int x = 0; x < size; x++) {
            int x0 = x * w / size, x1 = Math.max(x0 + 1, (x + 1) * w / size);
            for (int y = 0; y < size; y++) {
                int y0 = y * h / size, y1 = Math.max(y0 + 1, (y + 1) * h / size);
                int r = 0, g = 0, b = 0, n = 0;
                for (int sx = x0; sx < x1; sx++) {
                    for (int sy = y0; sy < y1; sy++) {
                        int c = coverSource.getPixel(sx, sy);
                        r += (c >> 16) & 255;
                        g += (c >> 8) & 255;
                        b += c & 255;
                        n++;
                    }
                }
                image.setPixel(x, y, 0xFF000000 | (r / n) << 16 | (g / n) << 8 | (b / n));
            }
        }
        Minecraft.getInstance().getTextureManager().register(COVER,
                new DynamicTexture(() -> "afkmod cover", image));
        coverSize = size;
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
        Add-Type -AssemblyName System.Web
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        $lastArt = ''
        $songKey = ''
        $tries = 0
        $art = ''
        $webKey = ''
        $webArt = ''
        while (Get-Process -Id $gamePid -ErrorAction SilentlyContinue) {
            try {
                $s = $manager.GetSessions() | Where-Object { $_.SourceAppUserModelId -like '*Spotify*' } | Select-Object -First 1
                if ($s) {
                    $m = Await ($s.TryGetMediaPropertiesAsync()) ([Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties])
                    $line = $s.GetTimelineProperties()
                    $playing = [string]$s.GetPlaybackInfo().PlaybackStatus -eq 'Playing'
                    $pos = $line.Position.TotalMilliseconds
                    if ($playing) { $pos += ([DateTimeOffset]::Now - $line.LastUpdatedTime).TotalMilliseconds }
                    # only read the cover for a new song (a few tries, as it can arrive late)
                    $newKey = "$($m.Artist)|$($m.Title)"
                    if ($newKey -ne $songKey) { $songKey = $newKey; $tries = 0; $art = '' }
                    $tries++
                    if ($tries -le 4) {
                    try {
                        if ($m.Thumbnail) {
                            $ras = Await ($m.Thumbnail.OpenReadAsync()) ([Windows.Storage.Streams.IRandomAccessStreamWithContentType])
                            $stream = [System.IO.WindowsRuntimeStreamExtensions]::AsStreamForRead($ras)
                            $img = [System.Drawing.Image]::FromStream($stream)
                            $small = New-Object System.Drawing.Bitmap $img, 512, 512
                            $out = New-Object System.IO.MemoryStream
                            $small.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
                            $art = [Convert]::ToBase64String($out.ToArray())
                            $small.Dispose(); $img.Dispose(); $stream.Dispose()
                        }
                    } catch {}
                    if (-not $art) {
                        # Windows gave no picture, so look the cover up online (once per song)
                        $key = "$($m.Artist) $($m.Title)"
                        if ($key -ne $webKey) {
                            $webKey = $key
                            $webArt = ''
                            try {
                                $q = [System.Web.HttpUtility]::UrlEncode($key)
                                $found = Invoke-RestMethod "https://itunes.apple.com/search?media=music&limit=1&term=$q" -TimeoutSec 4
                                if ($found.resultCount -gt 0) {
                                    $bytes = (New-Object Net.WebClient).DownloadData(($found.results[0].artworkUrl100 -replace '100x100', '600x600'))
                                    $img = [System.Drawing.Image]::FromStream((New-Object System.IO.MemoryStream (,$bytes)))
                                    $small = New-Object System.Drawing.Bitmap $img, 512, 512
                                    $out = New-Object System.IO.MemoryStream
                                    $small.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
                                    $webArt = [Convert]::ToBase64String($out.ToArray())
                                    $small.Dispose(); $img.Dispose()
                                }
                            } catch {}
                        }
                        $art = $webArt
                    }
                    }
                    $send = '='
                    if ($art -ne $lastArt) { $send = $art; $lastArt = $art }
                    [Console]::WriteLine("$(B64 $m.Title)|$(B64 $m.Artist)|$([long]$pos)|$([long]$line.EndTime.TotalMilliseconds)|$([int]$playing)|$send")
                } else {
                    $lastArt = ''
                    $songKey = ''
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

    private void tickVisuals(Minecraft client) {
        if (client.player == null || client.level == null) return;

        boolean raining = client.level.isRaining();
        boolean thundering = client.level.isThundering();
        if (weatherNotifier) {
            String message = null;
            if (thundering && !wasThundering) message = "A thunderstorm has started";
            else if (raining && !wasRaining) message = "It started raining";
            else if (!raining && wasRaining) message = "The rain stopped";
            if (message != null) client.player.displayClientMessage(Component.literal(message), true);
        }
        wasRaining = raining;
        wasThundering = thundering;

        boolean onGround = client.player.onGround();
        if (jumpCircles && wasOnGround && !onGround && client.player.getDeltaMovement().y > 0) {
            for (int i = 0; i < 24; i++) {
                double angle = Math.PI * 2 * i / 24;
                client.level.addParticle(ParticleTypes.END_ROD,
                        client.player.getX() + Math.cos(angle) * 0.8, client.player.getY() + 0.05,
                        client.player.getZ() + Math.sin(angle) * 0.8, 0, 0, 0);
            }
        }
        wasOnGround = onGround;
    }

    // Turns off clouds and entity shadows, and puts them back afterwards
    private void toggleFpsBooster() {
        var options = Minecraft.getInstance().options;
        fpsBooster = !fpsBooster;
        if (fpsBooster) {
            oldClouds = options.cloudStatus().get();
            oldShadows = options.entityShadows().get();
            options.cloudStatus().set(CloudStatus.OFF);
            options.entityShadows().set(false);
        } else {
            options.cloudStatus().set(oldClouds);
            options.entityShadows().set(oldShadows);
        }
    }

    private static final Identifier WHEEL = Identifier.fromNamespaceAndPath("afkmod", "wheel");
    private static final String[] TITLES = {"Visuals", "Client", "Themes"};
    private static final String[][] ENTRIES = {
        {"Custom Crosshair", "Weather Notifier", "Jump Circles", "FPS", "Coordinates"},
        {"AFK Mode", "Auto Rejoin", "HUD", "Inventory HUD", "Keystrokes",
         "Spotify Player", "FPS Booster"},
        {"Click GUI"},
    };

    private Hud hudFor(String name) {
        return switch (name) {
            case "Custom Crosshair" -> crossHud;
            case "FPS" -> fpsHud;
            case "Coordinates" -> coordsHud;
            case "AFK Mode" -> afkHud;
            case "Inventory HUD" -> invHud;
            case "Keystrokes" -> keysHud;
            case "Spotify Player" -> spotifyHud;
            case "Click GUI" -> themeHud;
            default -> null;
        };
    }

    private boolean isOn(String name) {
        return switch (name) {
            case "AFK Mode" -> enabled;
            case "Auto Rejoin" -> autoRejoin;
            case "HUD" -> hudOn;
            case "Weather Notifier" -> weatherNotifier;
            case "Jump Circles" -> jumpCircles;
            case "FPS Booster" -> fpsBooster;
            default -> hudFor(name).on;
        };
    }

    private void flip(String name) {
        switch (name) {
            case "AFK Mode" -> toggleAfk();
            case "Auto Rejoin" -> autoRejoin = !autoRejoin;
            case "HUD" -> hudOn = !hudOn;
            case "Weather Notifier" -> weatherNotifier = !weatherNotifier;
            case "Jump Circles" -> jumpCircles = !jumpCircles;
            case "FPS Booster" -> toggleFpsBooster();
            default -> hudFor(name).on = !hudFor(name).on;
        }
    }

    // Left click: toggle or drag. Right click: customise.
    private class Menu extends Screen {
        private Hud selected;   // has its settings box open
        private Hud dragging;
        private int grabX, grabY;
        private final float[] hsb = new float[3];   // colour of the selected piece
        private int picking = 0;                    // 1 = wheel, 2 = brightness bar
        private float wheelBrightness = -1;

        // animation state: 0 to 1
        private final java.util.Map<String, Float> slide = new java.util.HashMap<>();
        private long lastFrame = System.nanoTime();
        private float open = 0;

        Menu() {
            super(Component.literal("s3rv1v3r's AFK"));
        }

        private int columnX(int column) { return width / 2 - 176 + column * 118; }
        private int boxX() { return width - 104; }
        private int boxY() { return height - 176; }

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
            if (hudOn) for (Hud hud : huds) if (hud.on && movable(hud)) drawHud(g, hud);

            // same speed at any frame rate
            long now = System.nanoTime();
            float step = 1 - (float) Math.exp(-(now - lastFrame) / 60_000_000.0);
            lastFrame = now;
            open += (1 - open) * step;

            for (int c = 0; c < TITLES.length; c++) {
                int x = columnX(c);
                // columns drop in one after another
                int y = 20 - Math.round((1 - open) * (14 + c * 10));
                String[] names = ENTRIES[c];
                card(g, x, y, 114, 22 + names.length * 18, 0xF0131318);
                int active = 0;
                for (String name : names) if (isOn(name)) active++;
                String count = active + "/" + names.length;
                g.drawString(font, TITLES[c], x + 7, y + 7, 0xFFFFFFFF, false);
                g.drawString(font, count, x + 107 - font.width(count), y + 7, 0xFF8A8A92, false);
                for (int i = 0; i < names.length; i++) {
                    int ry = y + 20 + i * 18;
                    float t = slide.getOrDefault(names[i], isOn(names[i]) ? 1f : 0f);
                    t += ((isOn(names[i]) ? 1 : 0) - t) * step;
                    slide.put(names[i], t);
                    boolean on = isOn(names[i]);
                    boolean hover = inside(mouseX, mouseY, x + 3, ry, 108, 17);
                    card(g, x + 3, ry, 108, 17, hover ? 0xFF2C2C36 : 0xFF1E1E26);
                    // long names are drawn a little smaller so they fit
                    float scale = Math.min(1f, 80f / font.width(names[i]));
                    g.pose().pushMatrix();
                    g.pose().translate(x + 8, ry + 5);
                    g.pose().scale(scale, scale);
                    g.drawString(font, names[i], 0, 0, 0xFFE0E0E6, false);
                    g.pose().popMatrix();
                    if (names[i].equals("Click GUI")) {
                        g.drawString(font, "...", x + 98, ry + 4, themeHud.color, false);
                    } else {
                        card(g, x + 91, ry + 4, 17, 9, on ? themeHud.color : 0xFF45454F);
                        card(g, x + 92 + Math.round(t * 8), ry + 5, 7, 7, 0xFFFFFFFF);
                    }
                }
            }
            g.drawCenteredString(font, "Left click: on/off or drag. Right click: edit",
                    width / 2, height - 12, 0xFFB3B3B3);

            if (selected != null) {
                int bx = boxX(), y = boxY();
                card(g, bx, y, 100, 172, 0xF0121216);
                g.drawCenteredString(font, selected.name, bx + 50, y + 7, selected.color);
                drawWheel(g, bx + 50, y + 116);
                row(g, bx + 4, y + 21, 92, "Size", Math.round(selected.scale * 100) + "%",
                        0xFFFFFFFF, mouseX, mouseY);
                row(g, bx + 4, y + 41, 92, "Background", selected.background ? "ON" : "OFF",
                        0xFFFFFFFF, mouseX, mouseY);
                row(g, bx + 4, y + 61, 92, "Reset", "", 0xFFFFFFFF, mouseX, mouseY);
            }
        }

        private void select(Hud hud) {
            selected = hud;
            int c = hud.color;
            java.awt.Color.RGBtoHSB((c >> 16) & 255, (c >> 8) & 255, c & 255, hsb);
        }

        private void buildWheel(float brightness) {
            NativeImage image = new NativeImage(64, 64, true);
            for (int x = 0; x < 64; x++) {
                for (int y = 0; y < 64; y++) {
                    double dx = x - 31.5, dy = y - 31.5;
                    double dist = Math.hypot(dx, dy);
                    float hue = (float) (Math.atan2(dy, dx) / (Math.PI * 2));
                    image.setPixel(x, y, dist > 32 ? 0
                            : java.awt.Color.HSBtoRGB(hue, (float) (dist / 32), brightness));
                }
            }
            minecraft.getTextureManager().register(WHEEL,
                    new DynamicTexture(() -> "afkmod wheel", image));
            wheelBrightness = brightness;
        }

        // Around the wheel picks the colour, distance from the middle picks how strong it is
        private void drawWheel(GuiGraphics g, int cx, int cy) {
            if (wheelBrightness != hsb[2]) buildWheel(hsb[2]);
            g.blit(RenderPipelines.GUI_TEXTURED, WHEEL, cx - 32, cy - 32, 0, 0, 64, 64, 64, 64);
            double angle = hsb[0] * Math.PI * 2;
            int mx = cx + (int) Math.round(Math.cos(angle) * hsb[1] * 31);
            int my = cy + (int) Math.round(Math.sin(angle) * hsb[1] * 31);
            g.fill(mx - 3, my - 3, mx + 3, my + 3, 0xFF000000);
            g.fill(mx - 2, my - 2, mx + 2, my + 2, 0xFFFFFFFF);

            // brightness bar
            for (int i = 0; i < 80; i++) {
                g.fill(cx - 40 + i, cy + 38, cx - 39 + i, cy + 48,
                        java.awt.Color.HSBtoRGB(hsb[0], hsb[1], i / 79f));
            }
            int bar = cx - 40 + Math.round(hsb[2] * 79);
            g.fill(bar - 1, cy + 36, bar + 2, cy + 50, 0xFFFFFFFF);
        }

        private void pickColour(double mx, double my) {
            double dx = mx - (boxX() + 50);
            double dy = my - (boxY() + 116);
            if (picking == 1) {
                double hue = Math.atan2(dy, dx) / (Math.PI * 2);
                hsb[0] = (float) (hue < 0 ? hue + 1 : hue);
                hsb[1] = (float) Math.min(1, Math.hypot(dx, dy) / 32);
            } else {
                hsb[2] = (float) Math.max(0, Math.min(1, (dx + 40) / 79));
            }
            selected.color = java.awt.Color.HSBtoRGB(hsb[0], hsb[1], hsb[2]);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            double mx = event.x(), my = event.y();
            boolean right = event.button() == 1;
            int y = boxY();

            if (selected != null && inside(mx, my, boxX(), y, 100, 172)) {
                if (inside(mx, my, boxX(), y + 21, 100, 20)) {
                    // left click: bigger, right click: smaller
                    selected.scale = Math.max(0.5f, Math.min(2f, selected.scale + (right ? -0.25f : 0.25f)));
                } else if (inside(mx, my, boxX(), y + 41, 100, 20)) {
                    selected.background = !selected.background;
                } else if (inside(mx, my, boxX(), y + 61, 100, 20)) {
                    selected.x = selected.startX;
                    selected.y = selected.startY;
                    selected.scale = 1;
                    selected.background = true;
                } else if (Math.hypot(mx - (boxX() + 50), my - (y + 116)) <= 32) {
                    picking = 1;
                    pickColour(mx, my);
                } else if (inside(mx, my, boxX() + 8, y + 152, 84, 16)) {
                    picking = 2;
                    pickColour(mx, my);
                }
                return true;
            }

            for (int c = 0; c < TITLES.length; c++) {
                for (int i = 0; i < ENTRIES[c].length; i++) {
                    if (!inside(mx, my, columnX(c) + 3, 40 + i * 18, 108, 17)) continue;
                    String name = ENTRIES[c][i];
                    Hud hud = hudFor(name);
                    if (name.equals("Click GUI")) select(themeHud);
                    else if (right && hud != null) select(hud);
                    else if (!right) flip(name);
                    return true;
                }
            }

            for (int i = huds.length - 1; i >= 0; i--) {
                Hud hud = huds[i];
                if (hudOn && hud.on && movable(hud) && inside(mx, my, hud.x, hud.y,
                        (int) (hud.w * hud.scale), (int) (hud.h * hud.scale))) {
                    if (right) {
                        select(hud);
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
            if (picking != 0 && selected != null) {
                pickColour(event.x(), event.y());
                return true;
            }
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
            picking = 0;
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
