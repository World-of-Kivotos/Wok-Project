package com.miningdim.job.munitions.block;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.munitions.ModMunitionsBlocks;
import com.miningdim.power.PowerRegistry;
import com.miningdim.power.cable.EnergyCableBlock;
import com.miningdim.power.grid.EnergyNetworkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * launch/16-arms-minor 军火商回归用例 (job-munitions-08 / job-munitions-10)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MunitionsMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "munitions_minor";

    private MunitionsMinorGameTests() {
    }

    /** job-munitions-08: 线缆贴在军火台副格 (EXTENSION) 时能自动连接并将 FE 送入主格 BE。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH, timeoutTicks = 40)
    public static void cableAdjacentToBenchExtensionConnectsAndDeliversEnergyToMain(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos mainPos = helper.absolutePos(new BlockPos(0, 2, 1));
        MunitionsBenchBlock bench = (MunitionsBenchBlock) ModMunitionsBlocks.MUNITIONS_BENCH.get();
        BlockState mainState = bench.defaultBlockState()
                .setValue(MunitionsBenchBlock.FACING, Direction.NORTH)
                .setValue(MunitionsBenchBlock.PART, MunitionsBenchBlock.Part.MAIN)
                .setValue(MunitionsBenchBlock.LAYOUT, MunitionsBenchBlock.Layout.WIDE)
                .setValue(MunitionsBenchBlock.ACTIVE, false);
        level.setBlock(mainPos, mainState, Block.UPDATE_ALL);
        bench.setPlacedBy(level, mainPos, mainState, null, ItemStack.EMPTY);

        // FACING=NORTH + WIDE -> 副格在 EAST (+X)，线缆再往 EAST 贴副格（不与主格相邻）。
        BlockPos extPos = MunitionsBenchBlock.extensionPos(mainPos, mainState);
        BlockPos cablePos = extPos.east();
        helper.assertTrue(level.getBlockEntity(extPos) == null, "前提: 军火台副格不应挂载独立 BE");
        helper.assertTrue(bench.energyHostPos(level.getBlockState(extPos), extPos).equals(mainPos),
                "前提: EnergyProxyBlock#energyHostPos 应把副格指回主格");

        EnergyCableBlock cable = PowerRegistry.TUNGSTEN_HEAT_RESISTANT_CABLE.get();
        level.setBlock(cablePos, cable.defaultBlockState(), Block.UPDATE_ALL);

        helper.runAfterDelay(2, () -> {
            EnergyCableBlock.refreshConnectionState(level, cablePos);
            BlockState cableState = level.getBlockState(cablePos);
            helper.assertTrue(cableState.getValue(EnergyCableBlock.WEST),
                    "贴在军火台副格东侧的线缆 WEST 臂必须连通, state=" + cableState);

            EnergyNetworkManager manager = EnergyNetworkManager.get(level);
            int injected = manager.receiveIntoNetwork(cablePos, 4000, false);
            helper.assertTrue(injected > 0, "前提: 应能向线缆网注入测试 FE, injected=" + injected);

            helper.runAfterDelay(3, () -> {
                try {
                    helper.assertTrue(manager.debugEndpointCountAt(cablePos) >= 1,
                            "电网应识别副格代理的 FE 端点, count=" + manager.debugEndpointCountAt(cablePos));
                    MunitionsBenchBlockEntity mainBe = (MunitionsBenchBlockEntity) level.getBlockEntity(mainPos);
                    helper.assertTrue(mainBe != null, "前提: 主格 BE 应存在");
                    IEnergyStorage storage = mainBe.getCapability(ForgeCapabilities.ENERGY)
                            .orElseThrow(() -> new IllegalStateException("主格缺少 ENERGY 能力"));
                    helper.assertTrue(storage.getEnergyStored() > 0,
                            "线缆接副格供电后主格 FE 应大于 0, 实得=" + storage.getEnergyStored());
                } finally {
                    level.setBlock(cablePos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    level.setBlock(mainPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
                helper.succeed();
            });
        });
    }
}
