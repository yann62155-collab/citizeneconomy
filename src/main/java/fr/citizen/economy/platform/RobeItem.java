package fr.citizen.economy.platform;

import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.ItemAttributeModifiers;

import java.util.List;

/** Robe de l'Academie : se porte a la place du plastron, couvre tout le corps et ne protege pas. */
public class RobeItem extends ArmorItem {
    private final String robe;

    public RobeItem(Holder<ArmorMaterial> material, String robe, Properties props) {
        super(material, Type.CHESTPLATE, props);
        this.robe = robe;
    }

    public String robe() { return robe; }

    @Override
    public ItemAttributeModifiers getDefaultAttributeModifiers() { return ItemAttributeModifiers.EMPTY; }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext ctx, List<Component> lines, TooltipFlag flag) {
        lines.add(Component.translatable("item.citizeneconomy.robe_academie_" + robe + ".desc")
                .withStyle(net.minecraft.ChatFormatting.GRAY));
    }
}
