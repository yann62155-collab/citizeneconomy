package fr.citizen.economy.platform;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import fr.citizen.economy.service.EconomyException;
import fr.citizen.economy.service.HouseManager;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.concurrent.CompletionException;

/** /cmaison : maisons a louer (admins). */
public final class HouseCommands {
    private HouseCommands() { }

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("cmaison").requires(Admins::is)
                .executes(c -> help(c.getSource()))
                .then(Commands.literal("baton").executes(c -> baton(c.getSource())))
                .then(Commands.literal("creer").then(Commands.argument("nom", StringArgumentType.greedyString()).executes(c -> create(c.getSource(), StringArgumentType.getString(c, "nom")))))
                .then(Commands.literal("liste").executes(c -> list(c.getSource())))
                .then(Commands.literal("supprimer").then(Commands.argument("id", LongArgumentType.longArg(1)).executes(c -> delete(c.getSource(), LongArgumentType.getLong(c, "id")))))
                .then(Commands.literal("annuler").executes(c -> { if (c.getSource().getEntity() instanceof ServerPlayer p) HouseEvents.clearSelection(p.getUUID()); return ok(c.getSource(), "Sélection effacée."); })));
    }

    private static int help(CommandSourceStack src) {
        src.sendSystemMessage(Component.literal("⌂ Maisons à louer").withStyle(ChatFormatting.GOLD));
        src.sendSystemMessage(Component.literal("/cmaison baton — reçoit le bâton d'arpenteur : clic gauche = coin 1, clic droit = coin 2, accroupi + clic droit = porte").withStyle(ChatFormatting.GRAY));
        src.sendSystemMessage(Component.literal("/cmaison creer <nom> — crée la maison (elle apparaît chez les agents immobiliers) · /cmaison liste · /cmaison supprimer <n°> · /cmaison annuler").withStyle(ChatFormatting.GRAY));
        return 1;
    }

    private static int ok(CommandSourceStack src, String msg) { src.sendSystemMessage(Component.literal("⌂ " + msg).withStyle(ChatFormatting.GOLD)); return 1; }

    private static int err(CommandSourceStack src, String msg) { src.sendFailure(Component.literal(msg)); return 0; }

    private static int baton(CommandSourceStack src) {
        if (!(src.getEntity() instanceof ServerPlayer p)) return err(src, "Commande réservée aux joueurs.");
        ItemStack s = new ItemStack(ModItems.SURVEYOR.get());
        if (!p.getInventory().add(s)) p.drop(s, false);
        return ok(src, "Bâton d'arpenteur reçu : clic gauche = coin 1, clic droit = coin 2, accroupi + clic droit sur la porte.");
    }

    private static String message(Throwable t) {
        Throwable u = t instanceof CompletionException && t.getCause() != null ? t.getCause() : t;
        return u instanceof EconomyException ? u.getMessage() : "Erreur interne (voir les journaux du serveur).";
    }

    private static int create(CommandSourceStack src, String name) {
        if (!(src.getEntity() instanceof ServerPlayer p)) return err(src, "Commande réservée aux joueurs.");
        HouseEvents.Selection s = HouseEvents.selection(p.getUUID());
        if (s == null || s.a() == null || s.b() == null || s.door() == null)
            return err(src, "Sélectionnez d'abord les 2 coins et la porte avec le bâton d'arpenteur (/cmaison baton).");
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt == null) return err(src, "L'économie n'est pas démarrée.");
        rt.economy().houses.create(Admins.actor(p), name, s.dim(), s.a().getX(), s.a().getY(), s.a().getZ(), s.b().getX(), s.b().getY(), s.b().getZ(),
                s.door().getX(), s.door().getY(), s.door().getZ()).whenComplete((id, t) -> src.getServer().execute(() -> {
            if (t != null) { err(src, message(t)); return; }
            HouseEvents.clearSelection(p.getUUID());
            ok(src, "Maison n°" + id + " « " + name + " » créée : elle est dans la liste des agents immobiliers.");
            rt.refreshHouses();
        }));
        return 1;
    }

    private static int list(CommandSourceStack src) {
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt == null) return err(src, "L'économie n'est pas démarrée.");
        rt.economy().houses.all().whenComplete((hs, t) -> src.getServer().execute(() -> {
            if (t != null) { err(src, message(t)); return; }
            if (hs.isEmpty()) { ok(src, "Aucune maison."); return; }
            for (HouseManager.House h : hs)
                src.sendSystemMessage(Component.literal("n°" + h.id() + " « " + h.name() + " » " + h.dim() + " " + h.x1() + " " + h.y1() + " " + h.z1() + " → " + h.x2() + " " + h.y2() + " " + h.z2()
                        + " · " + ("RENTED".equals(h.status()) ? "louée à " + h.tenantName() + " (" + h.rent() + " écus/sem.)" : "OFFER".equals(h.status()) ? "offre en attente" : "libre"))
                        .withStyle(ChatFormatting.GRAY));
        }));
        return 1;
    }

    private static int delete(CommandSourceStack src, long id) {
        if (!(src.getEntity() instanceof ServerPlayer p)) return err(src, "Commande réservée aux joueurs.");
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt == null) return err(src, "L'économie n'est pas démarrée.");
        rt.economy().houses.delete(Admins.actor(p), id).whenComplete((r, t) -> src.getServer().execute(() -> {
            if (t != null) { err(src, message(t)); return; }
            ok(src, "Maison n°" + id + " supprimée.");
            rt.refreshHouses();
        }));
        return 1;
    }
}
