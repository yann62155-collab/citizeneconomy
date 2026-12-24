package fr.citizen.economy.platform;

import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.ui.HibouDirectory;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Lien optionnel avec le mod Hibou Postal (id « hiboupostal »), par réflexion : Citizen Economy n'en dépend pas
 * à la compilation et fonctionne sans lui. Les données du hibou ne sont lues que sur le thread serveur.
 */
final class HibouBridge implements HibouDirectory {
    private static final String DATA_CLASS = "fr.citizen.hiboupostal.data.OwlPostData";

    private final MinecraftServer server;
    private final Method get;
    private final Method findByNumber;
    private final Method getNumber;

    private HibouBridge(MinecraftServer server, Method get, Method findByNumber, Method getNumber) {
        this.server = server;
        this.get = get;
        this.findByNumber = findByNumber;
        this.getNumber = getNumber;
    }

    static HibouDirectory create(MinecraftServer server) {
        try {
            if (!ModList.get().isLoaded("hiboupostal")) return HibouDirectory.NONE;
            Class<?> data = Class.forName(DATA_CLASS);
            HibouDirectory d = new HibouBridge(server, data.getMethod("get", MinecraftServer.class),
                    data.getMethod("findByNumber", int.class), data.getMethod("getNumber", UUID.class));
            CitizenEconomy.LOGGER.info("Citizen Economy : mod Hibou Postal détecté, les joueurs peuvent aussi être désignés par leur numéro de hibou.");
            return d;
        } catch (Throwable t) {
            CitizenEconomy.LOGGER.warn("Citizen Economy : Hibou Postal présent mais inutilisable ({}), les noms RP sont utilisés.", t.toString());
            return HibouDirectory.NONE;
        }
    }

    @Override
    public boolean available() { return true; }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<UUID> findByNumber(int number) {
        return onServer(() -> {
            try {
                Object data = get.invoke(null, server);
                return (Optional<UUID>) findByNumber.invoke(data, number);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Override
    public int numberOf(UUID player) {
        return onServer(() -> {
            try {
                return (Integer) getNumber.invoke(get.invoke(null, server), player);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Expediteur fictif des lettres officielles (aucun joueur : pas d'accuse de retour). */
    static final UUID OFFICIAL = UUID.nameUUIDFromBytes("citizeneconomy:courrier-officiel".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    /**
     * Thread serveur : envoie une lettre scellee par hibou (livree comme une lettre de joueur : en main, boite aux lettres, ou a la connexion).
     * @return false si Hibou Postal ne permet pas l'envoi (version differente)
     */
    boolean sendLetter(UUID recipient, String senderName, String title, String body) {
        try {
            net.minecraft.resources.ResourceLocation itemId = net.minecraft.resources.ResourceLocation.parse("hiboupostal:sealed_letter");
            net.minecraft.resources.ResourceLocation compId = net.minecraft.resources.ResourceLocation.parse("hiboupostal:letter");
            if (!net.minecraft.core.registries.BuiltInRegistries.ITEM.containsKey(itemId)) return false;
            @SuppressWarnings("unchecked")
            net.minecraft.core.component.DataComponentType<Object> comp =
                    (net.minecraft.core.component.DataComponentType<Object>) net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_TYPE.get(compId);
            if (comp == null) return false;
            Object data = get.invoke(null, server);
            Class<?> letterContent = Class.forName("fr.citizen.hiboupostal.item.LetterContent");
            int number = (Integer) getNumber.invoke(data, recipient);
            String recipientName = String.valueOf(data.getClass().getMethod("getName", UUID.class).invoke(data, recipient));
            long now = System.currentTimeMillis();
            Object label = letterContent.getConstructor(String.class, int.class, String.class, int.class, String.class, String.class, long.class)
                    .newInstance(senderName, 0, recipientName, number, title, body, now);
            net.minecraft.world.item.ItemStack item = new net.minecraft.world.item.ItemStack(net.minecraft.core.registries.BuiltInRegistries.ITEM.get(itemId));
            item.set(comp, label);
            Class<?> pending = Class.forName("fr.citizen.hiboupostal.data.OwlPostData$PendingLetter");
            Object letter = pending.getConstructor(UUID.class, UUID.class, net.minecraft.world.item.ItemStack.class, boolean.class, letterContent, long.class)
                    .newInstance(recipient, OFFICIAL, item, false, label, now + 5_000L);
            data.getClass().getMethod("addPending", pending).invoke(data, letter);
            return true;
        } catch (Throwable t) {
            CitizenEconomy.LOGGER.warn("Citizen Economy : lettre par hibou impossible ({})", t.toString());
            return false;
        }
    }

    private <T> T onServer(Supplier<T> task) {
        if (server.isSameThread()) return task.get();
        return CompletableFuture.supplyAsync(task, server).join();
    }
}
