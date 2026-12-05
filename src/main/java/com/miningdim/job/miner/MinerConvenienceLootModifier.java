package com.miningdim.job.miner;

import com.miningdim.core.MiningConstants;
import com.miningdim.core.MiningServices;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.loot.IGlobalLootModifier;
import net.minecraftforge.common.loot.LootModifier;
import net.minecraftforge.common.util.FakePlayer;
import org.jetbrains.annotations.NotNull;

/**
 * 矿工手挖便利全局战利品修饰器 (job-core-miner-06): 对矿洞 region 内真实玩家手挖 (含连锁起始块)
 * 生效自动入包 (L2) 与自动熔炼 (L6 铁/铜, L8 金, 1:1 不增量)。
 *
 * <p>关键守卫: 连锁/隧道连带块在 {@link ChainMiningEngine} 中调用 {@code Block.getDrops} 时同样触发
 * Forge GLM，必须先检查 {@link ChainMiningEngine#inChainBreak()} 透传，否则连带块掉落会被提前清空，
 * 导致 {@link MinerFortune} 失效且 {@code replayEconomyOreCount} 归零。
 */
public final class MinerConvenienceLootModifier extends LootModifier {

    public static final Codec<MinerConvenienceLootModifier> CODEC = RecordCodecBuilder.create(
            instance -> codecStart(instance).apply(instance, MinerConvenienceLootModifier::new));

    public MinerConvenienceLootModifier(LootItemCondition[] conditions) {
        super(conditions);
    }

    @Override
    protected @NotNull ObjectArrayList<ItemStack> doApply(ObjectArrayList<ItemStack> generatedLoot,
                                                           LootContext context) {
        if (generatedLoot.isEmpty()) {
            return generatedLoot;
        }
        BlockState state = context.getParamOrNull(LootContextParams.BLOCK_STATE);
        Vec3 origin = context.getParamOrNull(LootContextParams.ORIGIN);
        if (state == null || origin == null) {
            return generatedLoot;
        }
        MinerSystem sys = MinerSystem.get();
        if (sys.chainEngine().inChainBreak()) {
            // 连锁/隧道回放期间由 onChainProduce / tunnelProduce 统一做时运、物化与经济计数回放。
            return generatedLoot;
        }
        Entity entity = context.getParamOrNull(LootContextParams.THIS_ENTITY);
        if (!(entity instanceof ServerPlayer player) || entity instanceof FakePlayer) {
            return generatedLoot;
        }
        ServerLevel level = context.getLevel();
        if (!level.dimension().equals(MiningConstants.MINING_LEVEL)) {
            return generatedLoot;
        }
        BlockPos pos = BlockPos.containing(origin);
        if (MiningServices.instanceManager().regionAt(pos.getX(), pos.getZ()) == null) {
            return generatedLoot;
        }

        int minerLevel = sys.minerLevel(player);
        MinerChargeState chargeState = sys.stateOf(player);
        boolean autoCollect = chargeState.toggled(MinerSkill.AUTO_COLLECT)
                && MinerSkills.autoCollectUnlocked(minerLevel);
        boolean autoSmelt = chargeState.toggled(MinerSkill.AUTO_SMELT)
                && MinerSkills.autoSmeltBaseUnlocked(minerLevel);
        if (!autoCollect && !autoSmelt) {
            return generatedLoot;
        }
        if (autoCollect) {
            AutoCollectSmelt.collect(player, minerLevel, generatedLoot, true, autoSmelt);
            return new ObjectArrayList<>();
        }
        // 仅开自动熔炼、未开自动入包: 1:1 替换为锭并继续按原版掉落。
        ObjectArrayList<ItemStack> smelted = new ObjectArrayList<>(generatedLoot.size());
        for (ItemStack stack : generatedLoot) {
            smelted.add(stack.isEmpty() ? stack : AutoCollectSmelt.smeltResult(level, stack, minerLevel));
        }
        return smelted;
    }

    @Override
    public Codec<? extends IGlobalLootModifier> codec() {
        return CODEC;
    }
}
