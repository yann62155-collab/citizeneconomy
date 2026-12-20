package fr.citizen.economy.platform;

import fr.citizen.economy.CitizenEconomy;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Serveur -> tous les joueurs : une maison de l'Académie gagne ou perd des points (bandeau en haut de l'écran). */
public record HousePointsPayload(String academy, String house, int color, int amount, String reason, String students)
        implements CustomPacketPayload {
    public static final Type<HousePointsPayload> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(CitizenEconomy.MOD_ID, "house_points"));
    public static final StreamCodec<ByteBuf, HousePointsPayload> CODEC = StreamCodec.composite(
            ByteBufCodecs.stringUtf8(80), HousePointsPayload::academy,
            ByteBufCodecs.stringUtf8(40), HousePointsPayload::house,
            ByteBufCodecs.INT, HousePointsPayload::color,
            ByteBufCodecs.VAR_INT, HousePointsPayload::amount,
            ByteBufCodecs.stringUtf8(200), HousePointsPayload::reason,
            ByteBufCodecs.stringUtf8(1000), HousePointsPayload::students,
            HousePointsPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
