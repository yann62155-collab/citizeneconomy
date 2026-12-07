package fr.citizen.economy.client;

import fr.citizen.economy.CitizenEconomy;
import net.minecraft.resources.ResourceLocation;

/** Textures du design system « Citizen HUD » embarquées dans citizeneconomy (9-slice). */
final class Sprites {
    static final ResourceLocation CADRE = id("cadre");
    static final ResourceLocation CADRE_VOILE = id("cadre_voile");
    static final ResourceLocation PARCHEMIN = id("parchemin");
    static final ResourceLocation ROULEAU = id("rouleau");
    static final ResourceLocation BOUTON = id("bouton");
    static final ResourceLocation BOUTON_SURVOL = id("bouton_survol");
    static final ResourceLocation BOUTON_PRINCIPAL = id("bouton_principal");
    static final ResourceLocation BOUTON_DANGER = id("bouton_danger");

    private Sprites() { }

    private static ResourceLocation id(String nom) {
        return ResourceLocation.fromNamespaceAndPath(CitizenEconomy.MOD_ID, "hud/" + nom);
    }
}
