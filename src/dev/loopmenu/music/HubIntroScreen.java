package dev.loopmenu.music;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Shown before the first share, and again when the hub has new rules: what is sent, and what happens with it. */
final class HubIntroScreen extends HubScreen {
    private final Runnable then;
    private final String terms;

    HubIntroScreen(HubSession hub, Screen parent, String terms, Runnable then) {
        super(hub, parent, StudioTab.text("hub.intro.title"));
        this.then = then;
        this.terms = terms;
    }

    @Override
    protected void init() {
        heading();
        int y = 28;
        String accepted = MenuMusicClient.hubStore().acceptedTerms();
        if (accepted != null && !accepted.equals(terms)) {
            y += text(StudioTab.yellow(StudioTab.text("hub.intro.changed")), left(), y, room()).getHeight() + 7;
        }
        for (String part : new String[] {"sent", "proof", "checked", "rules"}) {
            y += text(StudioTab.text("hub.intro." + part, hub.host()), left(), y, room()).getHeight() + 7;
        }
        bottomRow(
            Button.builder(CommonComponents.GUI_CONTINUE, b -> {
                MenuMusicClient.hubStore().acceptTerms(terms);
                then.run();
            }).build(),
            Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).build());
    }

    @Override
    public Component getNarrationMessage() {
        return CommonComponents.joinForNarration(title, StudioTab.text("hub.intro.sent"), StudioTab.text("hub.intro.proof"),
            StudioTab.text("hub.intro.checked"), StudioTab.text("hub.intro.rules", hub.host()));
    }
}
