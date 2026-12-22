package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** One item of the hub: a large picture, the facts, and the download. */
final class HubItemScreen extends HubScreen {
    private static final int PICTURE_Y = 26;

    private final HubItem item;
    private final Wallpaper picture;
    private final String facts;
    private Thumbnails pictures;
    private Button main;
    private MultiLineTextWidget line;
    /** Answer to a report. */
    private Component said = Component.empty();

    HubItemScreen(HubSession hub, Screen parent, HubItem item) {
        super(hub, parent, Component.literal(HubSession.title(item)));
        this.item = item;
        picture = HubSession.picture(item);
        facts = facts(item);
    }

    private static String facts(HubItem item) {
        List<String> l = new ArrayList<>();
        l.add(HubSession.author(item));
        l.add(HubSession.type(item).getString());
        HubItem.Picture w = item.wallpaper();
        if (w != null) {
            if (w.width() > 0) l.add(w.width() + "x" + w.height());
        }
        HubItem.Sound s = item.song();
        SongHint hint = item.preset() == null ? null : item.preset().songHint();
        if (s != null) {
            String length = MenuLogic.length(s.seconds());
            String title = HubSession.clean(s.title(), 60);
            if (item.type().equals("song")) l.add(length);
            else l.add(StudioTab.text("hub.song", length.isEmpty() ? title : title + " (" + length + ")").getString());
        } else if (hint != null) {
            l.add(StudioTab.text("hub.song.hint", HubSession.clean(hint.title(), 60)).getString());
        }
        if (item.size() > 0) l.add(HubSession.size(item.size()));
        l.add(StudioTab.text(item.downloads() == 1 ? "hub.downloads.one" : "hub.downloads", item.downloads()).getString());
        l.removeIf(String::isEmpty);
        return String.join("\n", l);
    }

    private int pictureWidth() {
        return Math.min(room() * 11 / 20, (height - PICTURE_Y - 64) * 16 / 9);
    }

    @Override
    protected void init() {
        heading();
        int w = pictureWidth();
        int x = left() + w + 8;
        text(Component.literal(facts), x, PICTURE_Y + 1, left() + room() - x).setMaxRows(w * 9 / 16 / 9);
        line = text(Component.empty(), left(), PICTURE_Y + w * 9 / 16 + 6, room());
        line.setMaxRows(3);
        main = Button.builder(Component.empty(), b -> press()).build();
        bottomRow(main,
            Button.builder(StudioTab.text("hub.report"), b -> hub.open(new HubReportScreen(hub, this, item, answer -> said = answer))).build(),
            back());
        update();
    }

    private void press() {
        if (MenuMusicClient.hubStore().have(item) != null) hub.use(item);
        else hub.startDownload(item);
        said = Component.empty();
        update();
    }

    @Override
    public void tick() {
        super.tick();
        update();
    }

    private void update() {
        HubSession.Transfer t = hub.download(item);
        boolean running = t != null && t.running;
        boolean have = !running && MenuMusicClient.hubStore().have(item) != null;
        boolean used = have && HubSession.inUse(item);
        main.active = !running && !used;
        main.setMessage(running ? StudioTab.text("hub.download.running", t.percent())
            : StudioTab.text(used ? "hub.inUse" : have ? "hub.use" : t != null ? "hub.retry" : "hub.download"));
        Component now = said;
        if (!running && t != null && t.error != null) now = StudioTab.red(Component.literal(t.error));
        else if (said.getString().isEmpty() && have) {
            Preset p = MenuMusicClient.presets().find(MenuMusicClient.hubStore().have(item).preset());
            SongHint hint = HubSession.wanted(p);
            now = hint != null ? StudioTab.yellow(StudioTab.text("hub.addCopy", hint.title())) : StudioTab.text("hub.have");
        }
        if (!now.equals(line.getMessage())) line.setMessage(now);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        super.extractRenderState(g, mouseX, mouseY, partial);
        int w = pictureWidth();
        int h = w * 9 / 16;
        int x = left();
        g.fill(x, PICTURE_Y, x + w, PICTURE_Y + h, 0xFF45454D);
        g.fill(x + 1, PICTURE_Y + 1, x + w - 1, PICTURE_Y + h - 1, 0xFF08080C);
        if (picture != null) {
            if (pictures == null) pictures = new Thumbnails(new GpuCanvas(), HubSession.RETRY_PICTURES, (p, pw, ph) -> hub.loadPicture(item, pw, ph));
            if (pictures.draw(g, picture, x + 1, PICTURE_Y + 1, w - 2, h - 2)) return;
        }
        Component c = picture == null ? Component.literal("\u266A ").append(HubSession.type(item)) : StudioTab.text("card.loading");
        g.text(font, c, x + (w - font.width(c)) / 2, PICTURE_Y + h / 2 - 4, 0xFFB0B0B8);
    }

    @Override
    public void removed() {
        if (pictures != null) pictures.close();
        pictures = null;
        super.removed();
    }

    @Override
    public Component getNarrationMessage() {
        return CommonComponents.joinForNarration(title, Component.literal(facts.replace("\n", ", ")));
    }
}
