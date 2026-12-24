package fr.citizen.economy.platform;

import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.service.HouseManager;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Maisons louees.
 * <ul>
 *   <li>Porte : seuls le locataire, les agents immobiliers (visites) et les admins l'ouvrent.</li>
 *   <li>Dans la zone : seul le locataire pose des blocs, meme si WorldGuard l'interdit ; il ne casse que ce qu'il a pose
 *       (la batisse de la maison reste intouchable). Maison libre : personne ne construit (sauf admins).</li>
 *   <li>Baton d'arpenteur (admins) : clic gauche = coin 1, clic droit = coin 2, accroupi + clic droit = porte.</li>
 * </ul>
 */
public final class HouseEvents {
    private static volatile List<HouseManager.House> houses = List.of();
    private static volatile Set<UUID> agents = Set.of();
    private static final Map<Long, Set<Long>> PLACED = new ConcurrentHashMap<>();
    private static final Map<UUID, Selection> SELECTIONS = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_MSG = new ConcurrentHashMap<>();

    /** Selection du baton d'arpenteur. */
    public record Selection(String dim, BlockPos a, BlockPos b, BlockPos door) {
        Selection with(String d, BlockPos na, BlockPos nb, BlockPos nd) { return new Selection(d, na, nb, nd); }
    }

    private HouseEvents() { }

    // ------------------------------------------------------------------ cache

    static void refresh(EconomyRuntime rt) {
        hookWorldGuard();
        houses = List.copyOf(rt.economy().houses.all().join());
        agents = Set.copyOf(rt.economy().houses.agents().join());
        Map<Long, Set<Long>> p = rt.economy().houses.placedBlocks().join();
        PLACED.keySet().retainAll(p.keySet());
        for (Map.Entry<Long, Set<Long>> e : p.entrySet()) { Set<Long> s = ConcurrentHashMap.newKeySet(); s.addAll(e.getValue()); PLACED.put(e.getKey(), s); }
    }

    public static Selection selection(UUID player) { return SELECTIONS.get(player); }

    public static void clearSelection(UUID player) { SELECTIONS.remove(player); }

    static String dim(LevelAccessor lv) { return lv instanceof Level l ? l.dimension().location().toString() : ""; }

    private static HouseManager.House at(LevelAccessor lv, BlockPos p) {
        String d = dim(lv);
        for (HouseManager.House h : houses) if (h.contains(d, p.getX(), p.getY(), p.getZ())) return h;
        return null;
    }

    private static HouseManager.House doorAt(LevelAccessor lv, BlockPos p) {
        String d = dim(lv);
        for (HouseManager.House h : houses) if (h.isDoor(d, p.getX(), p.getY(), p.getZ())) return h;
        return null;
    }

    private static boolean tenant(HouseManager.House h, ServerPlayer p) { return "RENTED".equals(h.status()) && p.getUUID().equals(h.tenant()); }

    private static boolean ownPlaced(HouseManager.House h, BlockPos pos) {
        Set<Long> s = PLACED.get(h.id());
        return s != null && s.contains(HouseManager.pack(pos.getX(), pos.getY(), pos.getZ()));
    }

    private static boolean mayBreak(ServerPlayer p, HouseManager.House h, BlockPos pos) { return Admins.is(p) || (tenant(h, p) && ownPlaced(h, pos)); }

    private static boolean mayPlace(ServerPlayer p, HouseManager.House h) { return Admins.is(p) || tenant(h, p); }

    private static boolean mayOpen(ServerPlayer p, HouseManager.House h) { return Admins.is(p) || tenant(h, p) || agents.contains(p.getUUID()); }

    private static void say(ServerPlayer p, String msg) {
        long now = System.currentTimeMillis();
        Long last = LAST_MSG.get(p.getUUID());
        if (last != null && now - last < 2000) return;
        LAST_MSG.put(p.getUUID(), now);
        p.displayClientMessage(Component.literal("⌂ " + msg).withStyle(ChatFormatting.RED), true);
    }

    private static void rememberPlaced(HouseManager.House h, BlockPos pos) {
        PLACED.computeIfAbsent(h.id(), k -> ConcurrentHashMap.newKeySet()).add(HouseManager.pack(pos.getX(), pos.getY(), pos.getZ()));
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt != null) rt.economy().houses.placed(h.id(), pos.getX(), pos.getY(), pos.getZ());
    }

    private static void forgetPlaced(HouseManager.House h, BlockPos pos) {
        Set<Long> s = PLACED.get(h.id());
        if (s != null) s.remove(HouseManager.pack(pos.getX(), pos.getY(), pos.getZ()));
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt != null) rt.economy().houses.removed(h.id(), pos.getX(), pos.getY(), pos.getZ());
    }

    // ------------------------------------------------------------------ enregistrement

    public static void register() {
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, HouseEvents::wandLeft);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGHEST, HouseEvents::wandRight);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGH, HouseEvents::onBreak);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGH, HouseEvents::onPlace);
        NeoForge.EVENT_BUS.addListener(EventPriority.HIGH, HouseEvents::onUse);
        // apres les protections (WorldGuard, claims...) : on leve leur refus pour le locataire
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, HouseEvents::overrideBreak);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, HouseEvents::overridePlace);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, HouseEvents::overrideUse);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, HouseEvents::overrideLeft);
    }

    // ------------------------------------------------------------------ baton d'arpenteur

    private static boolean wand(ServerPlayer p) {
        return p.getMainHandItem().is(ModItems.SURVEYOR.get()) && Admins.is(p);
    }

    private static void wandLeft(PlayerInteractEvent.LeftClickBlock e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p) || !wand(p)) return;
        e.setCanceled(true);
        if (e.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START) return;
        Selection s = SELECTIONS.getOrDefault(p.getUUID(), new Selection(dim(e.getLevel()), null, null, null));
        if (!s.dim().equals(dim(e.getLevel()))) s = new Selection(dim(e.getLevel()), null, null, null);
        SELECTIONS.put(p.getUUID(), s.with(s.dim(), e.getPos().immutable(), s.b(), s.door()));
        tellSelection(p, "Coin 1 : " + str(e.getPos()));
    }

    private static void wandRight(PlayerInteractEvent.RightClickBlock e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p) || !wand(p) || e.getHand() != net.minecraft.world.InteractionHand.MAIN_HAND) return;
        e.setCanceled(true);
        e.setCancellationResult(InteractionResult.SUCCESS);
        Selection s = SELECTIONS.getOrDefault(p.getUUID(), new Selection(dim(e.getLevel()), null, null, null));
        if (!s.dim().equals(dim(e.getLevel()))) s = new Selection(dim(e.getLevel()), null, null, null);
        BlockPos pos = e.getPos().immutable();
        if (p.isShiftKeyDown()) {
            if (e.getLevel().getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                    && e.getLevel().getBlockState(pos).getValue(net.minecraft.world.level.block.DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER)
                pos = pos.below();
            SELECTIONS.put(p.getUUID(), s.with(s.dim(), s.a(), s.b(), pos));
            tellSelection(p, "Porte : " + str(pos));
        } else {
            SELECTIONS.put(p.getUUID(), s.with(s.dim(), s.a(), pos, s.door()));
            tellSelection(p, "Coin 2 : " + str(pos));
        }
    }

    private static void tellSelection(ServerPlayer p, String what) {
        Selection s = SELECTIONS.get(p.getUUID());
        boolean ready = s != null && s.a() != null && s.b() != null && s.door() != null;
        p.sendSystemMessage(Component.literal("⌂ " + what).withStyle(ChatFormatting.GOLD)
                .append(Component.literal(ready ? "  — prêt : /cmaison creer <nom>" : "  — il faut les 2 coins et la porte (accroupi + clic droit)").withStyle(ChatFormatting.GRAY)));
    }

    static String str(BlockPos p) { return p.getX() + " " + p.getY() + " " + p.getZ(); }

    // ------------------------------------------------------------------ protection

    private static void onBreak(BlockEvent.BreakEvent e) {
        if (e.getLevel().isClientSide() || !(e.getPlayer() instanceof ServerPlayer p)) return;
        HouseManager.House h = at(e.getLevel(), e.getPos());
        if (h == null) return;
        if (mayBreak(p, h, e.getPos())) return; // le locataire : retire de la liste une fois la casse confirmee (overrideBreak)
        e.setCanceled(true);
        say(p, tenant(h, p) ? "La bâtisse de « " + h.name() + " » ne se casse pas : seulement ce que vous avez posé."
                : "« " + h.name() + " » : vous n'êtes pas le locataire de cette maison.");
    }

    private static List<BlockPos> positions(BlockEvent.EntityPlaceEvent e) {
        if (e instanceof BlockEvent.EntityMultiPlaceEvent m) {
            List<BlockPos> out = new ArrayList<>();
            for (BlockSnapshot s : m.getReplacedBlockSnapshots()) out.add(s.getPos());
            return out;
        }
        return List.of(e.getPos());
    }

    private static void onPlace(BlockEvent.EntityPlaceEvent e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p)) return;
        for (BlockPos pos : positions(e)) {
            HouseManager.House h = at(e.getLevel(), pos);
            if (h == null || mayPlace(p, h)) continue;
            e.setCanceled(true);
            say(p, "« " + h.name() + " » : seul le locataire construit dans cette maison.");
            return;
        }
    }

    private static void onUse(PlayerInteractEvent.RightClickBlock e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p)) return;
        HouseManager.House h = doorAt(e.getLevel(), e.getPos());
        if (h == null || mayOpen(p, h)) return;
        e.setCanceled(true);
        e.setCancellationResult(InteractionResult.FAIL);
        say(p, "« " + h.name() + " » est " + ("RENTED".equals(h.status()) ? "louée : seul le locataire a la clé." : "à louer : adressez-vous à un agent immobilier."));
    }

    // ------------------------------------------------------------------ au-dessus de WorldGuard (locataire uniquement)

    private static void overrideBreak(BlockEvent.BreakEvent e) {
        if (e.getLevel().isClientSide() || !(e.getPlayer() instanceof ServerPlayer p)) return;
        HouseManager.House h = at(e.getLevel(), e.getPos());
        if (h == null || !tenant(h, p) || !ownPlaced(h, e.getPos())) return;
        if (e.isCanceled()) e.setCanceled(false);
        forgetPlaced(h, e.getPos().immutable());
    }

    private static void overridePlace(BlockEvent.EntityPlaceEvent e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p)) return;
        List<BlockPos> ps = positions(e);
        HouseManager.House first = null;
        for (BlockPos pos : ps) {
            HouseManager.House h = at(e.getLevel(), pos);
            if (h == null || !tenant(h, p)) { if (e.isCanceled()) return; else continue; }
            first = h;
        }
        if (first == null) return;
        if (e.isCanceled()) e.setCanceled(false);
        for (BlockPos pos : ps) { HouseManager.House h = at(e.getLevel(), pos); if (h != null && tenant(h, p)) rememberPlaced(h, pos.immutable()); }
    }

    private static void overrideUse(PlayerInteractEvent.RightClickBlock e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p)) return;
        boolean blocked = e.isCanceled() || e.getUseBlock() == TriState.FALSE || e.getUseItem() == TriState.FALSE;
        if (!blocked) return;
        BlockPos pos = e.getPos();
        HouseManager.House door = doorAt(e.getLevel(), pos);
        if (door != null) {
            if (mayOpen(p, door)) { e.setCanceled(false); e.setUseBlock(TriState.DEFAULT); e.setUseItem(TriState.DEFAULT); }
            return;
        }
        HouseManager.House h = at(e.getLevel(), pos);
        if (h != null && tenant(h, p)) { e.setCanceled(false); e.setUseBlock(TriState.DEFAULT); e.setUseItem(TriState.DEFAULT); return; }
        if (e.getFace() != null && p.getItemInHand(e.getHand()).getItem() instanceof BlockItem) {
            HouseManager.House in = at(e.getLevel(), pos.relative(e.getFace()));
            if (in != null && tenant(in, p)) { e.setCanceled(false); e.setUseBlock(TriState.FALSE); e.setUseItem(TriState.TRUE); }
        }
    }

    private static void overrideLeft(PlayerInteractEvent.LeftClickBlock e) {
        if (e.getLevel().isClientSide() || !(e.getEntity() instanceof ServerPlayer p)) return;
        if (!e.isCanceled() && e.getUseBlock() != TriState.FALSE && e.getUseItem() != TriState.FALSE) return;
        HouseManager.House h = at(e.getLevel(), e.getPos());
        if (h != null && tenant(h, p) && ownPlaced(h, e.getPos())) { e.setCanceled(false); e.setUseBlock(TriState.DEFAULT); e.setUseItem(TriState.DEFAULT); }
    }

    // ------------------------------------------------------------------ port NeoForge de WorldGuard (de.kuro.worldguard)

    private static final String WG_EVENT = "de.kuro.worldguard.api.ProtectionDecisionEvent";
    private static volatile boolean wgRegistered;

    @SuppressWarnings({"unchecked", "rawtypes"})
    static void hookWorldGuard() {
        if (wgRegistered) return;
        Class<?> ev = null;
        for (ClassLoader cl : new ClassLoader[]{HouseEvents.class.getClassLoader(), Thread.currentThread().getContextClassLoader()}) {
            if (cl == null) continue;
            try { ev = Class.forName(WG_EVENT, false, cl); break; } catch (Throwable ignored) { }
        }
        if (ev == null) return;
        try {
            Consumer handler = (Consumer<Object>) HouseEvents::onWgDecision;
            NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, true, (Class) ev, handler);
            wgRegistered = true;
            CitizenEconomy.LOGGER.info("Maisons : accroché au port WorldGuard (le locataire construit dans sa maison).");
        } catch (Throwable t) {
            CitizenEconomy.LOGGER.warn("Maisons : impossible de s'accrocher au port WorldGuard", t);
        }
    }

    private static void onWgDecision(Object e) {
        try {
            if (Boolean.TRUE.equals(call(e, "isAllowed"))) return;
            String action = String.valueOf(call(e, "getAction"));
            if (!(call(e, "getActor") instanceof ServerPlayer p) || !(call(e, "getPos") instanceof BlockPos pos) || !(call(e, "getLevel") instanceof Level lv)) return;
            boolean ok;
            HouseManager.House door = doorAt(lv, pos);
            HouseManager.House h = at(lv, pos);
            switch (action) {
                case "PLACE", "BUCKET_EMPTY", "ITEM_ON_BLOCK" -> ok = h != null && tenant(h, p);
                case "BREAK", "BUCKET_FILL" -> ok = h != null && tenant(h, p) && ownPlaced(h, pos);
                case "USE", "INVENTORY" -> ok = (door != null && mayOpen(p, door)) || (h != null && tenant(h, p));
                default -> ok = false;
            }
            if (ok) e.getClass().getMethod("setAllowed", boolean.class).invoke(e, true);
        } catch (Throwable t) {
            CitizenEconomy.LOGGER.warn("Maisons : erreur sur ProtectionDecisionEvent", t);
        }
    }

    private static Object call(Object o, String m) throws Exception { return o.getClass().getMethod(m).invoke(o); }
}
