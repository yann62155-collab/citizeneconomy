package fr.citizen.economy.platform;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;

import java.util.Collection;
import java.util.UUID;

/**
 * Le joueur est-il encore whitelist ? Source : la whitelist de Citizen Discord (config/citizendiscord/whitelist.json),
 * sinon la whitelist de Minecraft. Les OP comptent comme whitelist.
 * null = impossible de savoir (aucune whitelist active, ou liste vide/illisible) : dans le doute, on ne reprend rien.
 */
final class Whitelist {
    private Whitelist() { }

    static Boolean isListed(MinecraftServer server, UUID id, String mcName) {
        PlayerList list = server.getPlayerList();
        GameProfile profile = new GameProfile(id, mcName);
        if (list.isOp(profile)) return true;
        try {
            Class<?> cfg = Class.forName("fr.citizen.discord.DiscordConfig");
            Object inst = cfg.getMethod("get").invoke(null);
            if (inst == null || !cfg.getField("whitelistActive").getBoolean(inst)) return null;
            Class<?> store = Class.forName("fr.citizen.discord.WhitelistStore");
            Object all = store.getMethod("all").invoke(null);
            if (!(all instanceof Collection<?> entries) || entries.isEmpty()) return null; // liste vide = sans doute pas chargee
            return (Boolean) store.getMethod("contains", String.class).invoke(null, mcName);
        } catch (ClassNotFoundException | LinkageError e) {
            // pas de Citizen Discord : whitelist de Minecraft
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
        if (!list.isUsingWhitelist() || list.getWhiteList().getEntries().isEmpty()) return null;
        return list.getWhiteList().isWhiteListed(profile);
    }
}
