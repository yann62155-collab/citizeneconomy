package fr.citizen.economy.client;

import com.mojang.blaze3d.systems.RenderSystem;
import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.platform.HousePointsPayload;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static fr.citizen.economy.client.Couleurs.*;

/**
 * Points de maison de l'Académie : bandeau centré en haut de l'écran, juste sous la barre « Le saviez-vous ? »,
 * annoncé par une sonnette. Maison et points en tête, puis la raison et les élèves cités. Les annonces se suivent.
 */
public final class HouseHud {
    static final long DURATION_MS = 9_000L;
    static final long SLIDE_MS = 350L;
    static final int TOP = 26;
    static final int PAD = 6;
    static final int MAX_QUEUE = 6;

    private static final ArrayDeque<HousePointsPayload> QUEUE = new ArrayDeque<>();
    private static HousePointsPayload current;
    private static long shownAt;

    private HouseHud() { }

    /** Appelé depuis le thread client. */
    public static void push(HousePointsPayload p) {
        if (current == null) show(p);
        else { if (QUEUE.size() >= MAX_QUEUE) QUEUE.pollFirst(); QUEUE.addLast(p); }
    }

    private static void show(HousePointsPayload p) {
        current = p;
        shownAt = System.currentTimeMillis();
        Minecraft mc = Minecraft.getInstance();
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BELL_BLOCK, 1.0f, 0.9f));
    }

    public static void register(RegisterGuiLayersEvent e) {
        e.registerAboveAll(ResourceLocation.fromNamespaceAndPath(CitizenEconomy.MOD_ID, "house_hud"), HouseHud::render);
    }

    private static void render(GuiGraphics g, DeltaTracker delta) {
        if (current == null) return;
        long now = System.currentTimeMillis();
        long age = now - shownAt;
        if (age >= DURATION_MS) {
            HousePointsPayload next = QUEUE.pollFirst();
            current = null;
            if (next == null) return;
            show(next);
            age = 0;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;
        Font font = mc.font;
        HousePointsPayload p = current;

        int width = Math.min(260, g.guiWidth() - 20);
        int inner = width - 2 * PAD;
        int houseColor = 0xFF000000 | brighten(p.color());
        String pts = (p.amount() > 0 ? "+" : "") + p.amount() + (Math.abs(p.amount()) > 1 ? " points" : " point");
        Component head = Component.literal(p.house()).withStyle(ChatFormatting.BOLD);
        List<FormattedCharSequence> reason = clamp(font.split(Component.literal(p.reason()), inner), 2);
        List<FormattedCharSequence> names = p.students().isEmpty() ? List.of()
                : clamp(font.split(Component.literal("Élèves : " + p.students()), inner), 2);

        int lh = font.lineHeight + 1;
        int h = PAD + 8 + 2 + lh + 4 + reason.size() * lh + names.size() * lh + 3 + 3 + PAD;

        // Descend depuis le haut à l'entrée, remonte à la sortie
        float slide = 1f;
        if (age < SLIDE_MS) slide = age / (float) SLIDE_MS;
        else if (age > DURATION_MS - SLIDE_MS) slide = (DURATION_MS - age) / (float) SLIDE_MS;
        slide = Math.max(0f, Math.min(1f, slide));
        float ease = 1f - (1f - slide) * (1f - slide);
        int x = (g.guiWidth() - width) / 2;
        int y = Math.round(-h + (h + TOP) * ease);

        RenderSystem.enableBlend();
        g.blitSprite(Sprites.CADRE_VOILE, x, y, width, h);
        g.fill(x + 2, y + 2, x + width - 2, y + 4, houseColor); // liseré aux couleurs de la maison

        int ty = y + PAD + 2;
        String academy = "⚜ " + p.academy() + " ⚜";
        g.drawString(font, academy, x + (width - font.width(academy)) / 2, ty, TEXTE_MUTE, true);
        ty += 10;
        int headW = font.width(head) + font.width("  " + pts);
        int hx = x + (width - headW) / 2;
        g.drawString(font, head, hx, ty, houseColor, true);
        g.drawString(font, "  " + pts, hx + font.width(head), ty, p.amount() >= 0 ? VERT_400 : ROUGE_400, true);
        ty += lh + 2;
        g.fill(x + PAD, ty, x + width - PAD, ty + 1, NUIT_600); // filet
        ty += 3;
        for (FormattedCharSequence l : reason) { g.drawString(font, l, x + (width - font.width(l)) / 2, ty, TEXTE_CLAIR, true); ty += lh; }
        for (FormattedCharSequence l : names) { g.drawString(font, l, x + (width - font.width(l)) / 2, ty, OR_300, true); ty += lh; }

        // Jauge de temps aux couleurs de la maison
        int by = y + h - PAD - 2;
        float left = 1f - Math.min(1f, age / (float) DURATION_MS);
        int bw = Math.round((inner) * left);
        g.fill(x + PAD, by, x + PAD + inner, by + 2, NUIT_950);
        if (bw > 0) g.fill(x + PAD, by, x + PAD + bw, by + 2, houseColor);
        RenderSystem.disableBlend();
    }

    private static List<FormattedCharSequence> clamp(List<FormattedCharSequence> l, int max) {
        return l.size() <= max ? l : new ArrayList<>(l.subList(0, max));
    }

    /** Éclaircit les couleurs trop sombres pour rester lisibles sur le voile. */
    private static int brighten(int rgb) {
        int r = (rgb >> 16) & 0xFF, gr = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        int max = Math.max(r, Math.max(gr, b));
        if (max >= 150) return rgb & 0xFFFFFF;
        float k = max == 0 ? 0 : 150f / max;
        if (max == 0) return 0x969696;
        return (Math.min(255, Math.round(r * k)) << 16) | (Math.min(255, Math.round(gr * k)) << 8) | Math.min(255, Math.round(b * k));
    }
}
