package fr.citizen.economy.client;

import com.mojang.blaze3d.systems.RenderSystem;
import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.platform.AnnouncementHudPayload;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;

import java.util.ArrayDeque;
import java.util.List;

import static fr.citizen.economy.client.Couleurs.*;

/**
 * Annonce publique d'entreprise (design system « Citizen HUD », composant AnnoncePublique) :
 * cadre voile à gauche de l'écran pendant 15 s — entreprise en tête, filet, titre, texte complet,
 * jauge de temps qui se vide. Entrée et sortie en glissant depuis la gauche. Les annonces se suivent.
 */
public final class AnnouncementHud {
    static final long DURATION_MS = 15_000L;
    static final long SLIDE_MS = 400L;
    static final int WIDTH = 130;
    static final int PAD = 6;
    static final int MAX_QUEUE = 5;
    static final int MAX_BODY_LINES = 14;

    private static final ArrayDeque<AnnouncementHudPayload> QUEUE = new ArrayDeque<>();
    private static AnnouncementHudPayload current;
    private static long shownAt;

    private AnnouncementHud() { }

    /** Appelé depuis le thread client. */
    public static void push(AnnouncementHudPayload p) {
        if (current == null) { current = p; shownAt = System.currentTimeMillis(); }
        else { if (QUEUE.size() >= MAX_QUEUE) QUEUE.pollFirst(); QUEUE.addLast(p); }
    }

    public static void register(RegisterGuiLayersEvent e) {
        e.registerAboveAll(ResourceLocation.fromNamespaceAndPath(CitizenEconomy.MOD_ID, "announcement_hud"), AnnouncementHud::render);
    }

    private static void render(GuiGraphics g, DeltaTracker delta) {
        if (current == null) return;
        long now = System.currentTimeMillis();
        long age = now - shownAt;
        if (age >= DURATION_MS) {
            current = QUEUE.pollFirst();
            shownAt = now;
            if (current == null) return;
            age = 0;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        Font font = mc.font;
        int inner = WIDTH - 2 * PAD;
        List<FormattedCharSequence> company = font.split(Component.literal(current.company()).withStyle(ChatFormatting.BOLD), inner);
        List<FormattedCharSequence> title = font.split(Component.literal(current.title()), inner);
        List<FormattedCharSequence> body = font.split(FormattedText.of(current.body()), inner);
        if (company.size() > 2) company = company.subList(0, 2);
        if (title.size() > 3) title = title.subList(0, 3);
        if (body.size() > MAX_BODY_LINES) body = body.subList(0, MAX_BODY_LINES);

        int lh = font.lineHeight + 1;
        int h = PAD + company.size() * lh + 7 + title.size() * lh + 2 + body.size() * lh + 4 + 3 + PAD;

        // Glisse depuis la gauche à l'entrée et à la sortie (8 px du bord une fois en place)
        float slide = 1f;
        if (age < SLIDE_MS) slide = age / (float) SLIDE_MS;
        else if (age > DURATION_MS - SLIDE_MS) slide = (DURATION_MS - age) / (float) SLIDE_MS;
        slide = Math.max(0f, Math.min(1f, slide));
        float ease = 1f - (1f - slide) * (1f - slide);
        int x = Math.round(-WIDTH + (WIDTH + 8) * ease);
        int y = Math.max(6, (g.guiHeight() - h) / 2);

        RenderSystem.enableBlend();
        g.blitSprite(Sprites.CADRE_VOILE, x, y, WIDTH, h);

        int tx = x + PAD;
        int ty = y + PAD;
        for (FormattedCharSequence l : company) { g.drawString(font, l, tx, ty, OR_300, true); ty += lh; }
        ty += 2;
        g.fill(tx, ty, x + WIDTH - PAD, ty + 1, NUIT_600);   // filet
        ty += 5;
        for (FormattedCharSequence l : title) { g.drawString(font, l, tx, ty, OR_300, true); ty += lh; }
        ty += 2;
        for (FormattedCharSequence l : body) { g.drawString(font, l, tx, ty, TEXTE_CLAIR, true); ty += lh; }

        // Jauge de temps : 3 px, or, se vide en 15 s
        int by = y + h - PAD - 3;
        int bw = inner;
        g.fill(tx, by, tx + bw, by + 3, NUIT_950);
        float left = 1f - Math.min(1f, age / (float) DURATION_MS);
        int fw = Math.round((bw - 2) * left);
        if (fw > 0) {
            g.fill(tx + 1, by + 1, tx + 1 + fw, by + 2, OR_500);
            g.fill(tx + 1, by + 2, tx + 1 + fw, by + 3, OR_700);
            g.fill(tx + 1, by, tx + 1 + fw, by + 1, OR_300);
        }
        RenderSystem.disableBlend();
    }
}
