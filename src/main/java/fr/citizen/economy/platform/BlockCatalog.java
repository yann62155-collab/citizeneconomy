package fr.citizen.economy.platform;

import fr.citizen.economy.ui.ItemCatalog;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tous les blocs du serveur (vanilla et mods) qui existent aussi sous forme d'objet, lus dans le registre du jeu.
 * Le registre est fige apres le chargement : la liste est construite une fois, au premier usage.
 */
final class BlockCatalog implements ItemCatalog {
    private volatile List<Entry> all;
    private final Map<String, Entry> byId = new ConcurrentHashMap<>();

    private List<Entry> all() {
        List<Entry> l = all;
        if (l == null) {
            synchronized (this) {
                if ((l = all) == null) {
                    List<Entry> built = new ArrayList<>();
                    for (ResourceLocation id : BuiltInRegistries.BLOCK.keySet()) {
                        Block block = BuiltInRegistries.BLOCK.get(id);
                        if (block.asItem() == Items.AIR) continue;
                        Entry e = new Entry(id.toString(), ItemCatalog.label(id.toString()));
                        built.add(e);
                        byId.put(e.id(), e);
                    }
                    built.sort(Comparator.comparing(Entry::label, String.CASE_INSENSITIVE_ORDER).thenComparing(Entry::id));
                    all = l = List.copyOf(built);
                }
            }
        }
        return l;
    }

    @Override
    public List<Entry> search(String query, int limit, int offset) {
        String[] words = (query == null ? "" : query.trim().toLowerCase(Locale.ROOT).replace(' ', '_')).split("_+");
        List<Entry> out = new ArrayList<>();
        int skipped = 0;
        for (Entry e : all()) {
            String hay = e.id().toLowerCase(Locale.ROOT);
            boolean ok = true;
            for (String w : words) if (!w.isEmpty() && !hay.contains(w)) { ok = false; break; }
            if (!ok) continue;
            if (skipped++ < offset) continue;
            out.add(e);
            if (out.size() >= limit) break;
        }
        return out;
    }

    @Override
    public Optional<Entry> get(String id) {
        all();
        return Optional.ofNullable(id == null ? null : byId.get(id.trim()));
    }

    @Override
    public boolean available() { return true; }
}
