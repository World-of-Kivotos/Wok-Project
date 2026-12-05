package com.miningdim.job.munitions;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.munitions.block.GunsmithAssemblyBenchBlock;
import com.miningdim.job.munitions.block.GunsmithPressBlock;
import com.miningdim.job.munitions.block.MunitionsBenchBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.PushReaction;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;

import java.util.List;

public final class ModMunitionsBlocks {

    private ModMunitionsBlocks() {
    }

    public static final DeferredRegister<Block> BLOCKS =
            DeferredRegister.create(ForgeRegistries.BLOCKS, MiningConstants.MODID);

    // 存量兼容 (审查 M-5): 旧注册名 "munitions_bench" 是 main 时代唯一军火台 (口径只由职业等级门控),
    // 区块按注册名持久化, 在役台若被降为低档会静默砍产能 —— 旧名保持全档能力 (1,10), 新档位一律用新注册名。
    // 参数: 注册名, 档位下标 (0 普通 .. 5 闪耀: 外观颜色与生产动画速度, 见 MunitionsBenchBlock#tier), 解锁等级, 最高有效等级。
    public static final RegistryObject<Block> MUNITIONS_BENCH = registerBench("munitions_bench", 0, 1, 10);
    public static final RegistryObject<Block> MUNITIONS_BENCH_MEDIUM = registerBench("munitions_bench_medium", 1, 3, 4);
    public static final RegistryObject<Block> MUNITIONS_BENCH_HIGH = registerBench("munitions_bench_high", 2, 5, 6);
    public static final RegistryObject<Block> MUNITIONS_BENCH_SUPERIOR = registerBench("munitions_bench_superior", 3, 7, 8);
    public static final RegistryObject<Block> MUNITIONS_BENCH_TRANSCENDENT = registerBench("munitions_bench_transcendent", 4, 9, 9);
    public static final RegistryObject<Block> MUNITIONS_BENCH_RADIANT = registerBench("munitions_bench_radiant", 5, 10, 10);
    public static final RegistryObject<Block> GUNSMITH_PRESS = BLOCKS.register("gunsmith_press",
            () -> new GunsmithPressBlock(
                    BlockBehaviour.Properties.copy(Blocks.IRON_BLOCK)
                            .strength(4.5F, 9.0F)
                            .requiresCorrectToolForDrops()
                            .noOcclusion(),
                    () -> ModMunitionsBlockEntities.GUNSMITH_PRESS.get()));
    public static final RegistryObject<Block> GUNSMITH_ASSEMBLY_BENCH = BLOCKS.register("gunsmith_assembly_bench",
            () -> new GunsmithAssemblyBenchBlock(
                    BlockBehaviour.Properties.copy(Blocks.IRON_BLOCK)
                            .strength(4.5F, 9.0F)
                            .requiresCorrectToolForDrops()
                            .noOcclusion(),
                    () -> ModMunitionsBlockEntities.GUNSMITH_ASSEMBLY_BENCH.get()));

    public static final List<RegistryObject<Block>> ALL_BENCHES = List.of(
            MUNITIONS_BENCH,
            MUNITIONS_BENCH_MEDIUM,
            MUNITIONS_BENCH_HIGH,
            MUNITIONS_BENCH_SUPERIOR,
            MUNITIONS_BENCH_TRANSCENDENT,
            MUNITIONS_BENCH_RADIANT);

    private static RegistryObject<Block> registerBench(String name, int tier, int unlockLevel, int maxEffectiveLevel) {
        return BLOCKS.register(name,
                () -> new MunitionsBenchBlock(
                        BlockBehaviour.Properties.copy(Blocks.SMITHING_TABLE)
                                .noOcclusion()
                                .pushReaction(PushReaction.BLOCK),
                        () -> ModMunitionsBlockEntities.MUNITIONS_BENCH.get(),
                        tier,
                        unlockLevel,
                        maxEffectiveLevel));
    }

    public static Block[] allBenchBlocks() {
        return ALL_BENCHES.stream().map(RegistryObject::get).toArray(Block[]::new);
    }

    public static void register(IEventBus modBus) {
        BLOCKS.register(modBus);
    }
}
