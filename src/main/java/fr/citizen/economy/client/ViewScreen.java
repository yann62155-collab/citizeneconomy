package fr.citizen.economy.client;

import fr.citizen.economy.platform.ActionPayload;
import fr.citizen.economy.ui.View;
import fr.citizen.economy.ui.ViewCodec;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.*;

import static fr.citizen.economy.client.Couleurs.*;

/**
 * Ecran generique pilote par le serveur, au style du design system « Citizen HUD » :
 * parchemin a rouleaux, boutons en bois, champs sombres, confirmation en cadre sombre.
 * Dessin "immediat" : seuls les champs de saisie sont de vrais widgets, boutons et lignes sont dessines a la main.
 * Le client ne decide de rien : il affiche la vue recue et renvoie l'action cliquee.
 */
public final class ViewScreen extends Screen {
    private static final int INK = ENCRE_900;

    private record Rect(int x, int y, int w, int h) {
        boolean in(double mx, double my) { return mx >= x && mx < x + w && my >= y && my < y + h; }
    }
    private record Hit(Rect r, View.Btn btn) { }
    private static final class Row {
        List<FormattedCharSequence> text = List.of();
        int color = INK, height, textW;
        boolean header;
        List<View.Btn> btns = List.of();
    }

    private View view;
    private final Map<String, EditBox> boxes = new LinkedHashMap<>();
    private final Map<String, String> remembered = new HashMap<>();
    private final List<Row> rows = new ArrayList<>();
    private final List<Hit> hits = new ArrayList<>();
    private final List<Hit> bottomHits = new ArrayList<>();
    private int panelX, panelY, panelW, panelH, bodyTop, bodyBottom, contentH, scroll;
    private View.Btn pendingConfirm;
    private boolean waiting;
    private long waitingSince;

    public ViewScreen(View v) {
        super(Component.literal(v.title()));
        this.view = v;
    }

    public void update(View v) {
        if (v.id().equals(view.id()) && "err".equals(v.kind())) { // garde la saisie pour corriger une erreur
            for (Map.Entry<String, EditBox> e : boxes.entrySet()) remembered.put(e.getKey(), e.getValue().getValue());
        } else {
            remembered.clear();
            if (!v.id().equals(view.id())) scroll = 0;
        }
        this.view = v;
        this.waiting = false;
        this.pendingConfirm = null;
        rebuild();
    }

    @Override
    protected void init() { rebuild(); }

    @Override
    public boolean isPauseScreen() { return false; }

    // ------------------------------------------------------------------ mise en page

    private void rebuild() {
        clearWidgets();
        boxes.clear();
        rows.clear();
        Font font = this.font;
        panelW = Math.min(width - 16, 440);
        panelH = height - 16;
        panelX = (width - panelW) / 2;
        panelY = 8;
        int inner = panelW - 24;

        // zone basse : boutons (qui passent a la ligne) puis champs
        int btnRows = 0, cx = 0;
        for (View.Btn b : view.buttons()) {
            int w = font.width(b.label()) + 14;
            if (cx > 0 && cx + w > inner) { btnRows++; cx = 0; }
            cx += w + 4;
        }
        if (!view.buttons().isEmpty()) btnRows++;
        int buttonsH = btnRows * 20;
        int nf = view.fields().size();
        int fieldCols = nf > 3 ? 2 : 1;
        int fieldRows = (nf + fieldCols - 1) / fieldCols;
        int fieldsH = fieldRows * 30;
        int bottomTop = panelY + panelH - 8 - buttonsH;
        int fieldsTop = bottomTop - (nf > 0 ? fieldsH + 4 : 0);

        int msgH = view.message().isEmpty() ? 0 : 16;
        bodyTop = panelY + 30 + msgH;
        bodyBottom = fieldsTop - 4;

        // champs
        int colW = (inner - (fieldCols - 1) * 8) / fieldCols;
        for (int i = 0; i < nf; i++) {
            View.Field f = view.fields().get(i);
            int col = i % fieldCols, row = i / fieldCols;
            int fx = panelX + 12 + col * (colW + 8);
            int fy = fieldsTop + row * 30 + 11;
            EditBox eb = new EditBox(font, fx + 4, fy + 4, colW - 8, 12, Component.literal(f.label()));
            eb.setBordered(false);
            eb.setTextColor(TEXTE_CLAIR & 0xFFFFFF);
            eb.setMaxLength(Math.max(1, f.max()));
            eb.setValue(remembered.getOrDefault(f.id(), f.value()));
            addRenderableWidget(eb);
            boxes.put(f.id(), eb);
        }

        // lignes defilantes
        contentH = 0;
        for (View.Line l : view.lines()) {
            Row r = new Row();
            r.header = l.style().equals("h");
            r.color = switch (l.style()) {
                case "g" -> OR_700; case "r" -> ROUGE_600; case "m" -> ENCRE_600; case "h" -> ROUGE_800; default -> INK;
            };
            r.btns = l.btns();
            int btnsW = 0;
            for (View.Btn b : r.btns) btnsW += font.width(b.label()) + 12;
            if (!r.btns.isEmpty()) btnsW += 2 * r.btns.size();
            r.textW = Math.max(60, inner - 8 - btnsW);
            r.text = l.text().isEmpty() ? List.of() : font.split(Component.literal(l.text()), r.textW);
            int textH = Math.max(1, r.text.size()) * 10;
            r.height = Math.max(r.text.isEmpty() ? 6 : textH, r.btns.isEmpty() ? 0 : 16) + (r.header ? 6 : 2);
            rows.add(r);
            contentH += r.height;
        }
        clampScroll();
    }

    private void clampScroll() {
        int max = Math.max(0, contentH - (bodyBottom - bodyTop));
        scroll = Math.max(0, Math.min(scroll, max));
    }

    // ------------------------------------------------------------------ dessin

    @Override
    public void renderBackground(GuiGraphics g, int mx, int my, float pt) {
        g.fill(0, 0, width, height, 0xB0000000);
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float pt) {
        if (waiting && System.currentTimeMillis() - waitingSince > 4000) waiting = false;
        renderBackground(g, mx, my, pt);
        hits.clear();
        bottomHits.clear();
        Font font = this.font;

        // parchemin et ses deux rouleaux (textures 9-slice du design system)
        RenderSystem.enableBlend();
        g.blitSprite(Sprites.PARCHEMIN, panelX, panelY, panelW, panelH);
        g.blitSprite(Sprites.ROULEAU, panelX - 3, panelY - 3, panelW + 6, 6);
        g.blitSprite(Sprites.ROULEAU, panelX - 3, panelY + panelH - 3, panelW + 6, 6);

        // titre + couronne, filet
        crown(g, panelX + 10, panelY + 7);
        g.drawString(font, Component.literal(view.title()).withStyle(ChatFormatting.BOLD), panelX + 34, panelY + 11, ENCRE_900, false);
        g.fill(panelX + 8, panelY + 26, panelX + panelW - 8, panelY + 27, PARCHEMIN_400);

        // message
        if (!view.message().isEmpty()) {
            int col = switch (view.kind()) { case "ok" -> VERT_600; case "err" -> ROUGE_600; default -> ENCRE_600; };
            String m = font.plainSubstrByWidth(view.message(), panelW - 28);
            g.fill(panelX + 8, panelY + 31, panelX + panelW - 8, panelY + 46, PARCHEMIN_200);
            g.fill(panelX + 8, panelY + 31, panelX + 11, panelY + 46, col);
            g.drawString(font, m, panelX + 16, panelY + 35, col, false);
            if (font.width(view.message()) > panelW - 28 && mx >= panelX && mx < panelX + panelW && my >= panelY + 31 && my < panelY + 46)
                g.renderTooltip(font, font.split(Component.literal(view.message()), 300), mx, my);
        }

        // lignes
        g.enableScissor(panelX + 4, bodyTop, panelX + panelW - 4, bodyBottom);
        int y = bodyTop - scroll;
        boolean blocked = pendingConfirm != null;
        for (Row r : rows) {
            if (y + r.height >= bodyTop && y <= bodyBottom) {
                int ty = y + (r.header ? 4 : 1);
                int tx = panelX + 12;
                for (FormattedCharSequence seq : r.text) { g.drawString(font, seq, tx, ty, r.color, false); ty += 10; }
                if (r.header) g.fill(panelX + 12, y + r.height - 2, panelX + panelW - 12, y + r.height - 1, OR_700);
                int bx = panelX + panelW - 12;
                for (int i = r.btns.size() - 1; i >= 0; i--) {
                    View.Btn b = r.btns.get(i);
                    int w = font.width(b.label()) + 12;
                    bx -= w;
                    Rect rect = new Rect(bx, y + 1, w, 14);
                    boolean visible = rect.y() >= bodyTop - 2 && rect.y() + rect.h() <= bodyBottom + 2;
                    drawButton(g, rect, b.label(), !blocked && visible && my >= bodyTop && my < bodyBottom && rect.in(mx, my));
                    if (visible) hits.add(new Hit(rect, b));
                    bx -= 2;
                }
            }
            y += r.height;
        }
        g.disableScissor();
        if (contentH > bodyBottom - bodyTop) { // barre de defilement
            int trackH = bodyBottom - bodyTop;
            int thumbH = Math.max(14, trackH * trackH / contentH);
            int thumbY = bodyTop + (int) ((long) (trackH - thumbH) * scroll / Math.max(1, contentH - trackH));
            g.fill(panelX + panelW - 8, bodyTop, panelX + panelW - 5, bodyBottom, PARCHEMIN_200);
            g.fill(panelX + panelW - 8, thumbY, panelX + panelW - 5, thumbY + thumbH, BOIS_500);
        }

        // libelles des champs
        int nf = view.fields().size();
        int fieldCols = nf > 3 ? 2 : 1;
        int inner = panelW - 24;
        int colW = (inner - (fieldCols - 1) * 8) / fieldCols;
        int fieldsTop = bodyBottom + 4;
        for (int i = 0; i < nf; i++) {
            View.Field f = view.fields().get(i);
            int col = i % fieldCols, row = i / fieldCols;
            int fx = panelX + 12 + col * (colW + 8);
            g.drawString(font, font.plainSubstrByWidth(f.label(), colW), fx, fieldsTop + row * 30 + 1, ENCRE_600, false);
        }

        // boutons du bas
        int cx = panelX + 12, cy = panelY + panelH - 8 - ((countBtnRows(font, inner)) * 20) + 2;
        for (View.Btn b : view.buttons()) {
            int w = font.width(b.label()) + 14;
            if (cx > panelX + 12 && cx + w > panelX + 12 + inner) { cx = panelX + 12; cy += 20; }
            Rect rect = new Rect(cx, cy, w, 16);
            drawButton(g, rect, b.label(), !blocked && rect.in(mx, my));
            bottomHits.add(new Hit(rect, b));
            cx += w + 4;
        }

        // champs de saisie : case sombre creusee, contour or quand le champ est actif
        for (EditBox eb : boxes.values()) {
            int bx = eb.getX() - 4, by = eb.getY() - 4, bw = eb.getWidth() + 8, bh = 16;
            g.fill(bx, by, bx + bw, by + bh, eb.isFocused() ? OR_500 : NUIT_950);
            g.fill(bx + 1, by + 1, bx + bw - 1, by + bh - 1, NUIT_800);
            g.fill(bx + 1, by + 1, bx + bw - 1, by + 2, NUIT_950);
            g.fill(bx + 1, by + bh - 2, bx + bw - 1, by + bh - 1, NUIT_600);
            eb.render(g, mx, my, pt); // pas de super.render : il redessinerait le fond
        }

        if (waiting) g.drawString(font, "…", panelX + panelW - 20, panelY + 11, ENCRE_600, false);
        if (pendingConfirm != null) renderConfirm(g, mx, my);
    }

    private int countBtnRows(Font font, int inner) {
        int rowsN = 0, cx = 0;
        for (View.Btn b : view.buttons()) {
            int w = font.width(b.label()) + 14;
            if (cx > 0 && cx + w > inner) { rowsN++; cx = 0; }
            cx += w + 4;
        }
        return view.buttons().isEmpty() ? 0 : rowsN + 1;
    }

    private void drawButton(GuiGraphics g, Rect r, String label, boolean hover) {
        drawButton(g, r, label, hover, false);
    }

    /** Bouton en bois du design system ; {@code principal} = bouton or (action attendue). */
    private void drawButton(GuiGraphics g, Rect r, String label, boolean hover, boolean principal) {
        RenderSystem.enableBlend();
        g.blitSprite(hover ? Sprites.BOUTON_SURVOL : (principal ? Sprites.BOUTON_PRINCIPAL : Sprites.BOUTON), r.x(), r.y(), r.w(), r.h());
        int tw = font.width(label);
        g.drawString(font, label, r.x() + (r.w() - tw) / 2, r.y() + (r.h() - 8) / 2, hover ? OR_300 : TEXTE_CLAIR, true);
    }

    /** Couronne dessinee par rectangles (aucune texture necessaire). */
    private void crown(GuiGraphics g, int x, int y) {
        int c = OR_500, d = OR_700;
        g.fill(x, y + 10, x + 16, y + 14, c);
        g.fill(x, y + 14, x + 16, y + 15, d);
        g.fill(x, y + 3, x + 3, y + 10, c);
        g.fill(x + 6, y + 1, x + 10, y + 10, c);
        g.fill(x + 13, y + 3, x + 16, y + 10, c);
        g.fill(x + 1, y + 1, x + 3, y + 3, ROUGE_600);
        g.fill(x + 7, y - 1, x + 9, y + 1, ROUGE_600);
        g.fill(x + 13, y + 1, x + 15, y + 3, ROUGE_600);
    }

    private Rect yesRect, noRect;

    private void renderConfirm(GuiGraphics g, int mx, int my) {
        g.fill(0, 0, width, height, 0xA0000000);
        int w = Math.min(280, width - 20);
        List<FormattedCharSequence> txt = font.split(Component.literal(pendingConfirm.confirm()), w - 24);
        int h = 44 + txt.size() * 10 + 8;
        int x = (width - w) / 2, y = (height - h) / 2;
        RenderSystem.enableBlend();
        g.blitSprite(Sprites.CADRE, x, y, w, h);
        g.drawString(font, Component.literal("Confirmation").withStyle(ChatFormatting.BOLD), x + 10, y + 7, OR_300, true);
        g.fill(x + 8, y + 17, x + w - 8, y + 18, NUIT_600);
        int ty = y + 22;
        for (FormattedCharSequence s : txt) { g.drawString(font, s, x + 12, ty, TEXTE_CLAIR, true); ty += 10; }
        yesRect = new Rect(x + w / 2 - 70, y + h - 24, 64, 16);
        noRect = new Rect(x + w / 2 + 6, y + h - 24, 64, 16);
        drawButton(g, yesRect, "Confirmer", yesRect.in(mx, my), true);
        drawButton(g, noRect, "Annuler", noRect.in(mx, my));
    }

    // ------------------------------------------------------------------ interactions

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button != 0) return super.mouseClicked(mx, my, button);
        if (pendingConfirm != null) {
            if (yesRect != null && yesRect.in(mx, my)) { View.Btn b = pendingConfirm; pendingConfirm = null; send(b); }
            else if (noRect != null && noRect.in(mx, my)) pendingConfirm = null;
            return true;
        }
        for (Hit h : bottomHits) if (h.r().in(mx, my)) { fire(h.btn()); return true; }
        if (my >= bodyTop && my < bodyBottom) for (Hit h : hits) if (h.r().in(mx, my)) { fire(h.btn()); return true; }
        return super.mouseClicked(mx, my, button);
    }

    private void fire(View.Btn b) {
        if (waiting) return;
        if (b.confirm() != null && !b.confirm().isEmpty()) pendingConfirm = b;
        else send(b);
    }

    private void send(View.Btn b) {
        Map<String, String> args = new LinkedHashMap<>(b.args());
        if (!b.action().equals("open")) {
            for (Map.Entry<String, EditBox> e : boxes.entrySet()) args.put(e.getKey(), e.getValue().getValue());
            args.put("_n", view.nonce());
        } else {
            args.put("_v", view.id());
        }
        waiting = true;
        waitingSince = System.currentTimeMillis();
        PacketDistributor.sendToServer(new ActionPayload(b.action(), ViewCodec.argsToJson(args)));
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double sx, double sy) {
        if (pendingConfirm != null) return true;
        scroll -= (int) (sy * 14);
        clampScroll();
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        if (pendingConfirm != null) {
            if (key == 256) { pendingConfirm = null; return true; }
            return true;
        }
        if (boxes.values().stream().noneMatch(EditBox::isFocused)) {
            switch (key) {
                case 264 -> { scroll += 14; clampScroll(); return true; }  // bas
                case 265 -> { scroll -= 14; clampScroll(); return true; }  // haut
                case 266 -> { scroll -= 80; clampScroll(); return true; }  // page haut
                case 267 -> { scroll += 80; clampScroll(); return true; }  // page bas
                default -> { }
            }
        }
        return super.keyPressed(key, scan, mods);
    }
}
