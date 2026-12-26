package fr.citizen.economy.client;

import fr.citizen.economy.platform.ModItems;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;

/** Robes de l'Academie : portees au plastron, elles descendent jusqu'aux pieds (jambes du modele d'armure visibles). */
public final class RobeRender {
    private RobeRender() { }

    public static void register(RegisterClientExtensionsEvent e) {
        e.registerItem(new IClientItemExtensions() {
            @Override
            public HumanoidModel<?> getHumanoidArmorModel(LivingEntity entity, ItemStack stack, EquipmentSlot slot, HumanoidModel<?> original) {
                if (slot == EquipmentSlot.CHEST) {
                    original.rightLeg.visible = true;
                    original.leftLeg.visible = true;
                }
                return original;
            }
        }, ModItems.robes().toArray(new Item[0]));
    }
}
