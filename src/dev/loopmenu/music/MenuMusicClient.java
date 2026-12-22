package dev.loopmenu.music;

import dev.loopmenu.music.MenuLogic.Rect;
import dev.loopmenu.music.MenuLogic.ScreenKind;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.PopupScreen;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.ServerReconfigScreen;
import net.minecraft.client.sounds.MusicManager;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.Music;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MenuMusicClient implements ClientModInitializer {
    /** stopPlaying also pushes back vanilla's next song, so it is repeated now and then, not only when a song is heard. */
    private static final int VANILLA_HOLD_TICKS = 15;

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static MusicSettings settings = new MusicSettings();
    private static Path configFile;
    private static SongLibrary library;
    private static WallpaperLibrary wallpapers;
    private static PresetStore presets;
    private static HubStore hubStore;
    private static SongPlayer player;
    private static WallpaperPlayer wallpaperPlayer;
    private static boolean wallpaperLoaded;
    private static boolean drawingFailed;
    private static boolean stopped;
    private static int holdCountdown;
    private static final int RECHECK_TICKS = 100;
    private static int recheck;
    private static Button titleButton;
    private static final Identifier LATE = Identifier.fromNamespaceAndPath("loopmenumusic", "late");
    /** Background events that already have our listener. Fabric gives a screen new events when it is set up again. */
    private static final Set<Event<ScreenEvents.AfterBackground>> LISTENED = Collections.newSetFromMap(new WeakHashMap<>());

    @Override
    public void onInitializeClient() {
        configFile = FabricLoader.getInstance().getConfigDir().resolve("loopmenumusic.json");
        settings = MusicSettings.load(configFile);
        Path game = FabricLoader.getInstance().getGameDir();
        library = new SongLibrary(game.resolve("menu_songs"));
        wallpapers = new WallpaperLibrary(game.resolve("menu_wallpapers"));
        presets = new PresetStore(game.resolve("menu_presets"));
        hubStore = new HubStore(configFile.resolveSibling("loopmenumusic-hub.json"));
        wallpaperPlayer = new WallpaperPlayer();
        library.refresh();
        wallpapers.resolve(settings.wallpaper()); // so that the first scan reads this one early
        wallpapers.refresh();
        presets.refresh();

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            boolean owns = update(mc, mc.gui.screen());
            updateWallpaper(mc);
            // A chosen file that was locked, still syncing or deleted: look again now and then while on the title screen.
            if (++recheck >= RECHECK_TICKS && !stopped && mc.gui.screen() instanceof TitleScreen) {
                recheck = 0;
                if (settings.enabled() && settings.song().startsWith(Song.FILE_PREFIX)) library.refresh();
                if (settings.wallpaper().startsWith(Wallpaper.FILE_PREFIX)) wallpapers.refresh();
            }
            if (owns) holdVanillaMusic(mc);
            else holdCountdown = 0;
        });
        // Run after other mods have placed their title screen widgets, so the button can pick a free corner.
        ScreenEvents.AFTER_INIT.addPhaseOrdering(Event.DEFAULT_PHASE, LATE);
        ScreenEvents.AFTER_INIT.register(LATE, (mc, screen, width, height) -> {
            if (screen instanceof TitleScreen) addTitleButton(mc, screen, width, height);
            listen(ScreenEvents.afterBackground(screen));
            update(mc, screen);
            updateWallpaper(mc);
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(mc -> {
            stopped = true;
            save();
            if (player != null) player.close();
            wallpaperPlayer.close();
            settings.awaitSaved(2000);
            presets.awaitSaved(2000);
            hubStore.awaitSaved(1000);
            SongHints.game().awaitSaved(1000);
        });
    }

    static MusicSettings settings() {
        return settings;
    }

    static void save() {
        settings.saveLater(configFile);
    }

    static SongLibrary library() {
        return library;
    }

    static WallpaperLibrary wallpapers() {
        return wallpapers;
    }

    static PresetStore presets() {
        return presets;
    }

    static HubStore hubStore() {
        return hubStore;
    }

    /** What is wrong with the song now playing, in red, or null. */
    static Component songProblem() {
        if (player == null) return null;
        String error = player.songError();
        return player.failed() ? StudioTab.red(StudioTab.text("failed")) : error != null ? StudioTab.red(Component.literal(error)) : null;
    }

    /** What is wrong with the wallpaper now showing, in red, or null. */
    static Component wallpaperProblem() {
        if (drawingFailed) return StudioTab.red(StudioTab.text("wallpaper.failed"));
        String error = wallpaperPlayer.error();
        return error == null ? null : StudioTab.red(Component.literal(error));
    }

    static Component anyProblem() {
        Component song = songProblem();
        return song != null ? song : wallpaperProblem();
    }

    /** What the menu plays: the chosen song, or the built-in one when its file is gone or not read yet. */
    static Song currentSong() {
        Song song = library.resolve(settings.song());
        return song == null ? Song.BUILTIN : song;
    }

    /** What the menu shows: the chosen wallpaper, or none when its file is gone or not read yet. */
    static Wallpaper currentWallpaper() {
        Wallpaper w = wallpapers.resolve(settings.wallpaper());
        return w == null ? Wallpaper.NONE : w;
    }

    static void apply(Preset p) {
        settings.setSong(p.song());
        settings.setWallpaper(p.wallpaper());
        settings.setSpeed(p.speed());
        settings.setFit(p.fit());
        settings.setPreset(p.id());
        save();
    }

    /** Saves what is chosen now, which makes it the active preset. */
    static Preset savePreset(String name) {
        Preset p = presets.save(name, settings.song(), settings.wallpaper(), settings.speed(), settings.fit());
        settings.setPreset(p.id());
        save();
        return p;
    }

    /** The preset last applied, or null once anything it sets has been changed. */
    static Preset activePreset() {
        Preset p = presets.find(settings.preset());
        return p != null && p.song().equals(settings.song()) && p.wallpaper().equals(settings.wallpaper())
            && p.speed() == settings.speed() && p.fit() == settings.fit() ? p : null;
    }

    private static ScreenKind kind(Screen screen) {
        if (screen instanceof TitleScreen) return ScreenKind.TITLE;
        if (screen instanceof OurScreen) return ScreenKind.OURS;
        return screen != null && screen.getClass().getName().startsWith("net.minecraft.") && !passing(screen)
            ? ScreenKind.VANILLA : ScreenKind.OTHER;
    }

    /** Screens on the way into, out of or between worlds. A wallpaper would only flash up on them. */
    private static boolean passing(Screen screen) {
        return screen instanceof LevelLoadingScreen || screen instanceof ServerReconfigScreen || screen instanceof ConnectScreen
            || screen instanceof GenericMessageScreen || screen instanceof ProgressScreen || screen instanceof PopupScreen;
    }

    private static void updateWallpaper(Minecraft mc) {
        if (stopped || drawingFailed) return;
        Screen screen = mc.gui.screen();
        boolean world = mc.level != null;
        if (world || screen instanceof ServerReconfigScreen) {
            wallpaperPlayer.set(Wallpaper.NONE); // a world gets the memory back
            wallpaperLoaded = false;
            return;
        }
        // Between two servers there is no world for a moment either: load only for a screen that shows the wallpaper.
        if (!wallpaperLoaded && !MenuLogic.showsWallpaper(kind(screen), false, settings.allMenus())) return;
        Wallpaper w = wallpapers.resolve(settings.wallpaper());
        if (w == null) return;
        wallpaperPlayer.set(w);
        wallpaperLoaded = true;
    }

    private static void listen(Event<ScreenEvents.AfterBackground> event) {
        if (!LISTENED.add(event)) return;
        event.addPhaseOrdering(Event.DEFAULT_PHASE, LATE); // over what other mods draw as a background
        event.register(LATE, (screen, g, mouseX, mouseY, partial) -> drawWallpaper(screen, g));
    }

    private static void drawWallpaper(Screen screen, GuiGraphicsExtractor g) {
        if (stopped || drawingFailed) return;
        ScreenKind kind = kind(screen);
        if (!MenuLogic.showsWallpaper(kind, Minecraft.getInstance().level != null, settings.allMenus())) return;
        try {
            wallpaperPlayer.draw(g, g.guiWidth(), g.guiHeight(), settings.fit(), kind == ScreenKind.VANILLA ? (float) settings.dim() : 0);
        } catch (Throwable t) {
            // A menu without its wallpaper is better than a crash.
            drawingFailed = true;
            LOG.error("Could not draw the wallpaper, so it stays off until the game is restarted", t);
            wallpaperPlayer.close();
        }
    }

    /** Pushes the wanted state to the player. Returns whether vanilla menu music should be held off. */
    private static boolean update(Minecraft mc, Screen screen) {
        if (stopped) return false;
        boolean owns = MenuLogic.ownsMenu(settings.enabled(), kind(screen), mc.level != null, mc.gui.overlay() != null);
        Song song = owns ? library.resolve(settings.song()) : null;
        if (player == null) {
            if (!owns) return false;
            if (song == null) return true; // the songs folder is still being read; hold vanilla music and wait
            player = new SongPlayer(song);
        }
        if (owns) {
            if (song != null) player.setSong(song);
            float master = mc.options.getSoundSourceVolume(SoundSource.MASTER);
            player.setVolume(MenuLogic.effectiveVolume(settings.volume(), master));
            player.setSpeed((float) settings.speed());
        }
        player.setPlaying(MenuLogic.shouldPlay(owns, settings.pauseWhenUnfocused(), mc.isWindowActive()));
        return owns && !player.failed() && player.songError() == null;
    }

    private static void holdVanillaMusic(Minecraft mc) {
        MusicManager music = mc.getMusicManager();
        Music wanted = mc.getSituationalMusic();
        boolean playing = music.getCurrentMusicTranslationKey() != null
            || wanted != null && music.isPlayingMusic(wanted);
        if (--holdCountdown <= 0 || playing) {
            music.stopPlaying();
            holdCountdown = VANILLA_HOLD_TICKS;
        }
    }

    private static void addTitleButton(Minecraft mc, Screen screen, int width, int height) {
        List<AbstractWidget> widgets = Screens.getWidgets(screen);
        widgets.remove(titleButton);
        List<Rect> taken = new ArrayList<>();
        for (AbstractWidget w : widgets) taken.add(new Rect(w.getX(), w.getY(), w.getWidth(), w.getHeight()));
        Rect r = MenuLogic.placeButton(width, height, 20, taken);
        Component name = Component.translatable("loopmenumusic.title");
        titleButton = Button.builder(Component.literal("\u266A"), b -> mc.gui.setScreen(new StudioScreen(screen)))
            .bounds(r.x(), r.y(), r.w(), r.h())
            .tooltip(Tooltip.create(name))
            .createNarration(text -> Component.translatable("gui.narrate.button", name))
            .build();
        widgets.add(titleButton);
    }
}
