package fr.citizen.economy.platform;

import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.service.AcademyManager;
import fr.citizen.economy.service.Coins;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.crafting.Ingredient;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

/** Pieces physiques : bronze 1, argent 10, or 100, platine 1000 écus. */
public final class ModItems {
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(CitizenEconomy.MOD_ID);
    public static final DeferredRegister<CreativeModeTab> TABS = DeferredRegister.create(Registries.CREATIVE_MODE_TAB, CitizenEconomy.MOD_ID);

    public static final DeferredItem<Item> BRONZE = ITEMS.registerSimpleItem("coin_bronze", new Item.Properties().stacksTo(64));
    public static final DeferredItem<Item> SILVER = ITEMS.registerSimpleItem("coin_silver", new Item.Properties().stacksTo(64));
    public static final DeferredItem<Item> GOLD = ITEMS.registerSimpleItem("coin_gold", new Item.Properties().stacksTo(64).rarity(Rarity.UNCOMMON));
    public static final DeferredItem<Item> PLATINUM = ITEMS.registerSimpleItem("coin_platinum", new Item.Properties().stacksTo(64).rarity(Rarity.RARE));
    /** Piece academique : gagnee par les eleves (1 par heure de jeu), rachetee par la banque. */
    /** Baton d'arpenteur (admins) : coins et porte des maisons a louer. */
    public static final DeferredItem<Item> SURVEYOR = ITEMS.registerSimpleItem("baton_arpenteur", new Item.Properties().stacksTo(1).rarity(Rarity.EPIC));
    public static final DeferredItem<Item> ACADEMY_COIN = ITEMS.registerSimpleItem("piece_academique", new Item.Properties().stacksTo(64).rarity(Rarity.UNCOMMON));

    /** Robes de l'Academie (aucune protection) : grise sans maison, puis celle de la maison. */
    public static final DeferredRegister<ArmorMaterial> MATERIALS = DeferredRegister.create(Registries.ARMOR_MATERIAL, CitizenEconomy.MOD_ID);
    private static final Map<String, DeferredItem<RobeItem>> ROBES = new LinkedHashMap<>();
    static {
        for (String robe : AcademyManager.ROBES) {
            String id = "robe_academie_" + robe;
            DeferredHolder<ArmorMaterial, ArmorMaterial> mat = MATERIALS.register(id, () -> {
                Map<ArmorItem.Type, Integer> def = new EnumMap<>(ArmorItem.Type.class);
                for (ArmorItem.Type t : ArmorItem.Type.values()) def.put(t, 0);
                return new ArmorMaterial(def, 0, SoundEvents.ARMOR_EQUIP_LEATHER, () -> Ingredient.EMPTY,
                        List.of(new ArmorMaterial.Layer(ResourceLocation.fromNamespaceAndPath(CitizenEconomy.MOD_ID, id))), 0f, 0f);
            });
            ROBES.put(robe, ITEMS.register(id, () -> new RobeItem(mat, robe,
                    new Item.Properties().stacksTo(1).rarity(AcademyManager.ROBE_GRISE.equals(robe) ? Rarity.COMMON : Rarity.UNCOMMON))));
        }
    }

    public static RobeItem robe(String robe) {
        DeferredItem<RobeItem> it = ROBES.get(robe);
        return it == null ? null : it.get();
    }

    public static List<RobeItem> robes() {
        List<RobeItem> out = new ArrayList<>();
        for (DeferredItem<RobeItem> it : ROBES.values()) out.add(it.get());
        return out;
    }

    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> TAB = TABS.register("main", () -> CreativeModeTab.builder()
            .title(Component.translatable("itemGroup.citizeneconomy"))
            .icon(() -> new ItemStack(GOLD.get()))
            .displayItems((params, out) -> {
                out.accept(BRONZE.get());
                out.accept(SILVER.get());
                out.accept(GOLD.get());
                out.accept(PLATINUM.get());
                out.accept(ACADEMY_COIN.get());
                out.accept(SURVEYOR.get());
                for (DeferredItem<RobeItem> r : ROBES.values()) out.accept(r.get());
            }).build());

    private ModItems() { }

    public static void register(IEventBus bus) {
        MATERIALS.register(bus);
        ITEMS.register(bus);
        TABS.register(bus);
    }

    /** Index = ordinal de {@link Coins.Denomination} (platine, or, argent, bronze). */
    public static Item byDenomination(int ordinal) {
        return switch (Coins.Denomination.values()[ordinal]) {
            case PLATINE -> PLATINUM.get();
            case OR -> GOLD.get();
            case ARGENT -> SILVER.get();
            case BRONZE -> BRONZE.get();
        };
    }
}
