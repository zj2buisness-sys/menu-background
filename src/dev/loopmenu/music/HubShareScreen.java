package dev.loopmenu.music;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Title, the player's word that it may be shared, and the upload. */
final class HubShareScreen extends HubScreen {
    static final int MAX_TITLE = 60;

    private final String type;
    private final Wallpaper wallpaper;
    private final Song song;
    private final Preset preset;
    private String name;
    private boolean withSong;
    private boolean ticked;
    private boolean sent;
    private boolean asking;
    private String problem = "";
    private HubSession.Transfer transfer;
    private Button share;
    private Button songAnswer;
    private MultiLineTextWidget line;

    /** {@code preset}: null when a wallpaper or a song is shared by itself. */
    HubShareScreen(HubSession hub, Screen parent, String type, String name, Wallpaper wallpaper, Song song, Preset preset) {
        super(hub, parent, StudioTab.text("hub.share.heading", StudioTab.text("hub.type." + type)));
        this.type = type;
        this.name = HubSession.clean(name, MAX_TITLE);
        this.wallpaper = wallpaper;
        this.song = song;
        this.preset = preset;
    }

    private boolean ownSong() {
        return song != null && song.file() != null;
    }

    private boolean busy() {
        return transfer != null && transfer.running;
    }

    @Override
    protected void init() {
        heading();
        if (sent) {
            text(StudioTab.text("hub.share.sent", name), left(), 40, room());
            bottomRow(Button.builder(CommonComponents.GUI_DONE, b -> minecraft.gui.setScreen(studio())).build());
            return;
        }
        int y = 26;
        text(StudioTab.text("hub.share.name"), left(), y + 6, 60);
        int label = font.width(StudioTab.text("hub.share.name")) + 6;
        EditBox box = addRenderableWidget(new EditBox(font, left() + label, y, room() - label, 20, StudioTab.text("hub.share.name")));
        box.setMaxLength(MAX_TITLE);
        box.setValue(name);
        box.setEditable(!busy());
        box.setResponder(typed -> {
            name = typed;
            update();
        });
        y += 26;
        if (preset != null && ownSong()) {
            y += text(StudioTab.text("hub.share.song", song.title()), left(), y, room()).setMaxRows(2).getHeight() + 3;
            // The statement below covers other things after this, so the player has to make it again.
            Button answer = addRenderableWidget(Button.builder(StudioTab.text(withSong ? "hub.share.song.yes" : "hub.share.song.no"), b -> {
                withSong = !withSong;
                ticked = false;
                rebuildWidgets();
                setFocused(songAnswer); // the button is a new one
            }).bounds(left(), y, room(), 20).build());
            answer.active = !busy();
            songAnswer = answer;
            y += 23;
            y += text(StudioTab.text(withSong ? "hub.share.song.yes.note" : "hub.share.song.no.note"), left(), y, room()).getHeight() + 5;
        } else if (preset != null) {
            y += text(StudioTab.text("hub.share.song.builtin"), left(), y, room()).getHeight() + 5;
        }
        Checkbox tick = addRenderableWidget(Checkbox.builder(StudioTab.text("hub.share.own"), font).pos(left(), y).maxWidth(room())
            .selected(ticked).onValueChange((c, on) -> {
                ticked = on;
                update();
            }).build());
        tick.active = !busy();
        y += tick.getHeight() + 5;
        line = text(Component.empty(), left(), y, room());
        line.setMaxRows(Math.max(1, (height - 32 - y) / 9));
        share = Button.builder(StudioTab.text("hub.share"), b -> share()).build();
        bottomRow(share, back());
        update();
    }

    private Screen studio() {
        Screen s = this;
        while (s instanceof OurScreen o && o.under() != null && !(s instanceof StudioScreen)) s = o.under();
        return s;
    }

    private void share() {
        if (busy() || share == null || !share.active) return;
        asking = true;
        problem = "";
        hub.afterIntro(this, () -> {
            asking = false;
            if (minecraft.gui.screen() != this) hub.open(this); // the rules were read once more
            send();
        }, error -> {
            asking = false;
            problem = error;
        });
        // Back from the rules without accepting them, the button has to work again.
        if (!hub.askingTerms()) asking = false;
        if (!busy()) update();
    }

    private void send() {
        String title = HubSession.clean(name, MAX_TITLE);
        if (busy() || !ticked || title.isEmpty() || hub.upload() != null) return;
        name = title;
        boolean hinted = preset != null && ownSong() && !withSong;
        Song send = preset == null || withSong ? song : null;
        transfer = hub.startUpload(new HubUpload(type, title, wallpaper, send, preset == null ? 1 : preset.speed(),
            preset == null ? Fit.FILL : preset.fit(), hinted ? SongHint.of(song) : null, MenuMusicClient.hubStore().acceptedTerms(), ticked));
        rebuildWidgets();
    }

    @Override
    public void tick() {
        super.tick();
        if (transfer != null && !transfer.running) {
            sent = transfer.error == null;
            if (!sent) problem = transfer.error;
            transfer = null;
            rebuildWidgets();
            return;
        }
        if (!sent) update();
    }

    private void update() {
        boolean other = !busy() && hub.upload() != null;
        if (asking && !hub.askingTerms()) asking = false;
        share.active = !busy() && !asking && !other && ticked && !HubSession.clean(name, MAX_TITLE).isEmpty();
        Component now = busy() ? StudioTab.text("hub.share.running", transfer.percent())
            : other ? StudioTab.text("hub.share.other")
            : asking ? StudioTab.text("hub.loading")
            : !problem.isEmpty() ? StudioTab.red(Component.literal(problem))
            : StudioTab.text("hub.share.note");
        if (!now.equals(line.getMessage())) line.setMessage(now);
    }
}
