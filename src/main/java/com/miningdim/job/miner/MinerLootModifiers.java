package com.miningdim.job.miner;

import com.miningdim.core.MiningConstants;
import com.mojang.serialization.Codec;
import net.minecraftforge.common.loot.IGlobalLootModifier;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

/** 矿工手挖便利 (自动入包 / 自动熔炼) 全局战利品修饰器注册 (仿 {@code FarmerLootModifiers})。 */
public final class MinerLootModifiers {

    private static final DeferredRegister<Codec<? extends IGlobalLootModifier>> MODIFIERS =
            DeferredRegister.create(ForgeRegistries.Keys.GLOBAL_LOOT_MODIFIER_SERIALIZERS,
                    MiningConstants.MODID);

    @SuppressWarnings("unused")
    public static final RegistryObject<Codec<? extends IGlobalLootModifier>> MINER_CONVENIENCE =
            MODIFIERS.register("miner_convenience", () -> MinerConvenienceLootModifier.CODEC);

    private MinerLootModifiers() {
    }

    public static void register(IEventBus modBus) {
        MODIFIERS.register(modBus);
    }
}
