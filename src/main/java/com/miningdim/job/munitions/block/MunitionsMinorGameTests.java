package com.miningdim.job.munitions.block;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.munitions.ModMunitionsBlocks;
import com.miningdim.job.munitions.MunitionsConfig;
import com.miningdim.job.munitions.menu.GunsmithAssemblyMenu;
import com.miningdim.job.munitions.menu.GunsmithPressMenu;
import com.miningdim.power.PowerRegistry;
import com.miningdim.power.cable.EnergyCableBlock;
import com.miningdim.power.grid.EnergyNetworkManager;
import com.miningdim.testutil.ConfigBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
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

    @BeforeBatch(batch = BATCH)
    public static void resetMunitionsConfig(ServerLevel level) {
        ConfigBaseline.resetToDefaults(MunitionsConfig.GUNSMITH_ENABLED);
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

    /** job-munitions-10: 枪匠组装台归属与上锁保护主/副格访问、菜单 stillValid、挖掘、抗爆与旧档无主兼容。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void gunsmithAssemblyBenchLockProtectsMainAndSlaveParts(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        boolean prevEnabled = MunitionsConfig.GUNSMITH_ENABLED.get();
        BlockPos mainPos = helper.absolutePos(new BlockPos(1, 2, 1));
        GunsmithAssemblyBenchBlock block = (GunsmithAssemblyBenchBlock) ModMunitionsBlocks.GUNSMITH_ASSEMBLY_BENCH.get();
        BlockState mainState = block.defaultBlockState()
                .setValue(GunsmithAssemblyBenchBlock.FACING, Direction.NORTH)
                .setValue(GunsmithAssemblyBenchBlock.PART, GunsmithAssemblyBenchBlock.Part.MAIN)
                .setValue(GunsmithAssemblyBenchBlock.ACTIVE, false);
        BlockPos sidePos = GunsmithAssemblyBenchBlock.partPos(
                mainPos, Direction.NORTH, GunsmithAssemblyBenchBlock.Part.SIDE);
        ServerPlayer owner = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer stranger = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            MunitionsConfig.GUNSMITH_ENABLED.set(true);
            owner.teleportTo(level, mainPos.getX() + 0.5D, mainPos.getY(), mainPos.getZ() - 1.5D, 0.0F, 0.0F);
            stranger.teleportTo(level, mainPos.getX() + 0.5D, mainPos.getY(), mainPos.getZ() - 1.5D, 0.0F, 0.0F);
            owner.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            stranger.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

            level.setBlock(mainPos, mainState, Block.UPDATE_ALL);
            block.setPlacedBy(level, mainPos, mainState, owner, ItemStack.EMPTY);
            GunsmithAssemblyBenchBlockEntity be = (GunsmithAssemblyBenchBlockEntity) level.getBlockEntity(mainPos);
            helper.assertTrue(be != null && owner.getUUID().equals(be.owner()), "放置后应记录台主 UUID");
            helper.assertFalse(be.isLocked(), "新放置的组装台默认未上锁");

            // 未上锁时访客可打开并保持 stillValid。
            GunsmithAssemblyMenu strangerMenu = new GunsmithAssemblyMenu(1, stranger.getInventory(), mainPos);
            helper.assertTrue(strangerMenu.stillValid(stranger), "未上锁时访客菜单应有效");

            // 台主 Shift+空手右键从属格上锁。
            BlockState sideState = level.getBlockState(sidePos);
            owner.setShiftKeyDown(true);
            block.use(sideState, level, sidePos, owner, InteractionHand.MAIN_HAND, hitAt(sidePos));
            owner.setShiftKeyDown(false);
            helper.assertTrue(be.isLocked(), "台主 Shift+空手右键应上锁组装台");
            helper.assertFalse(strangerMenu.stillValid(stranger), "上锁后访客既有菜单 stillValid 必须立即失效");

            // 访客 Shift+空手右键不得解锁；普通右键主格与副格均被拒。
            stranger.setShiftKeyDown(true);
            block.use(mainState, level, mainPos, stranger, InteractionHand.MAIN_HAND, hitAt(mainPos));
            stranger.setShiftKeyDown(false);
            helper.assertTrue(be.isLocked(), "非台主不得切换组装台锁状态");

            block.use(mainState, level, mainPos, stranger, InteractionHand.MAIN_HAND, hitAt(mainPos));
            helper.assertTrue(stranger.containerMenu == stranger.inventoryMenu, "上锁后访客右键主格不得打开界面");
            block.use(sideState, level, sidePos, stranger, InteractionHand.MAIN_HAND, hitAt(sidePos));
            helper.assertTrue(stranger.containerMenu == stranger.inventoryMenu, "上锁后访客右键副格不得打开界面");

            // 挖掘、实体破坏与抗爆拦截 (主格与副格)。
            helper.assertTrue(block.getDestroyProgress(mainState, stranger, level, mainPos) == 0.0F,
                    "上锁组装台主格对访客挖掘进度应为 0");
            helper.assertTrue(block.getDestroyProgress(sideState, stranger, level, sidePos) == 0.0F,
                    "上锁组装台副格对访客挖掘进度应为 0");
            helper.assertFalse(block.onDestroyedByPlayer(sideState, level, sidePos, stranger, true, Fluids.EMPTY.defaultFluidState()),
                    "上锁组装台副格不得被访客直接破坏");
            helper.assertTrue(block.getExplosionResistance(sideState, level, sidePos, null)
                            == Blocks.BEDROCK.getExplosionResistance(),
                    "上锁组装台副格应具备基岩级抗爆");
            helper.assertFalse(block.canEntityDestroy(mainState, level, mainPos, stranger),
                    "上锁组装台应拒绝实体破坏");

            // 台主本人仍可正常打开与挖掘。
            block.use(mainState, level, mainPos, owner, InteractionHand.MAIN_HAND, hitAt(mainPos));
            helper.assertTrue(owner.containerMenu instanceof GunsmithAssemblyMenu, "台主应能打开自己上锁的组装台");
            helper.assertTrue(block.getDestroyProgress(mainState, owner, level, mainPos) > 0.0F,
                    "台主挖掘自己上锁的组装台进度应大于 0");

            // NBT 持久化往返 + D3 3.4 缺键旧档兼容 (无主未锁)。
            CompoundTag saved = be.saveWithoutMetadata();
            GunsmithAssemblyBenchBlockEntity restored = new GunsmithAssemblyBenchBlockEntity(mainPos, mainState);
            restored.load(saved);
            helper.assertTrue(owner.getUUID().equals(restored.owner()) && restored.isLocked(),
                    "组装台 Owner 与 Locked 必须经 NBT 完整往返");
            GunsmithAssemblyBenchBlockEntity legacy = new GunsmithAssemblyBenchBlockEntity(mainPos, mainState);
            legacy.load(new CompoundTag());
            helper.assertTrue(legacy.owner() == null && !legacy.isLocked() && legacy.canAccess(stranger),
                    "缺 Owner/Locked 的旧档组装台应视为无主未上锁");
        } finally {
            MunitionsConfig.GUNSMITH_ENABLED.set(prevEnabled);
            MockGameTestPlayers.logout(owner);
            MockGameTestPlayers.logout(stranger);
            for (GunsmithAssemblyBenchBlock.Part part : GunsmithAssemblyBenchBlock.Part.values()) {
                level.setBlock(GunsmithAssemblyBenchBlock.partPos(mainPos, Direction.NORTH, part),
                        Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            }
        }
        helper.succeed();
    }

    /** job-munitions-10: 枪匠冲压机归属与上锁保护访问、菜单 stillValid、挖掘、抗爆与旧档无主兼容。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void gunsmithPressLockProtectsAccessBreakAndLegacySave(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        boolean prevEnabled = MunitionsConfig.GUNSMITH_ENABLED.get();
        BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1));
        GunsmithPressBlock block = (GunsmithPressBlock) ModMunitionsBlocks.GUNSMITH_PRESS.get();
        BlockState state = block.defaultBlockState();
        ServerPlayer owner = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        ServerPlayer stranger = MockGameTestPlayers.makeMockSurvivalServerPlayerWithChannel(helper);
        try {
            MunitionsConfig.GUNSMITH_ENABLED.set(true);
            owner.teleportTo(level, pos.getX() + 0.5D, pos.getY(), pos.getZ() - 1.5D, 0.0F, 0.0F);
            stranger.teleportTo(level, pos.getX() + 0.5D, pos.getY(), pos.getZ() - 1.5D, 0.0F, 0.0F);
            owner.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            stranger.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);

            level.setBlock(pos, state, Block.UPDATE_ALL);
            block.setPlacedBy(level, pos, state, owner, ItemStack.EMPTY);
            GunsmithPressBlockEntity be = (GunsmithPressBlockEntity) level.getBlockEntity(pos);
            helper.assertTrue(be != null && owner.getUUID().equals(be.owner()), "放置冲压机后应记录台主 UUID");

            GunsmithPressMenu strangerMenu = new GunsmithPressMenu(2, stranger.getInventory(), pos);
            helper.assertTrue(strangerMenu.stillValid(stranger), "未上锁时访客冲压机菜单应有效");

            owner.setShiftKeyDown(true);
            block.use(state, level, pos, owner, InteractionHand.MAIN_HAND, hitAt(pos));
            owner.setShiftKeyDown(false);
            helper.assertTrue(be.isLocked(), "台主 Shift+空手右键应上锁冲压机");
            helper.assertFalse(strangerMenu.stillValid(stranger), "上锁后访客冲压机菜单 stillValid 必须失效");
            helper.assertFalse(strangerMenu.clickMenuButton(stranger, GunsmithPressMenu.BUTTON_START_PREVIEW),
                    "上锁后访客按钮包必须被拒");

            block.use(state, level, pos, stranger, InteractionHand.MAIN_HAND, hitAt(pos));
            helper.assertTrue(stranger.containerMenu == stranger.inventoryMenu, "上锁后访客不得打开冲压机");
            helper.assertTrue(block.getDestroyProgress(state, stranger, level, pos) == 0.0F,
                    "上锁冲压机对访客挖掘进度应为 0");
            helper.assertFalse(block.onDestroyedByPlayer(state, level, pos, stranger, true, Fluids.EMPTY.defaultFluidState()),
                    "上锁冲压机不得被访客直接破坏");
            helper.assertTrue(block.getExplosionResistance(state, level, pos, null)
                            == Blocks.BEDROCK.getExplosionResistance(),
                    "上锁冲压机应具备基岩级抗爆");
            helper.assertFalse(block.canEntityDestroy(state, level, pos, stranger),
                    "上锁冲压机应拒绝实体破坏");

            block.use(state, level, pos, owner, InteractionHand.MAIN_HAND, hitAt(pos));
            helper.assertTrue(owner.containerMenu instanceof GunsmithPressMenu, "台主应能打开自己上锁的冲压机");

            CompoundTag saved = be.saveWithoutMetadata();
            GunsmithPressBlockEntity restored = new GunsmithPressBlockEntity(pos, state);
            restored.load(saved);
            helper.assertTrue(owner.getUUID().equals(restored.owner()) && restored.isLocked(),
                    "冲压机 Owner 与 Locked 必须经 NBT 完整往返");
            GunsmithPressBlockEntity legacy = new GunsmithPressBlockEntity(pos, state);
            legacy.load(new CompoundTag());
            helper.assertTrue(legacy.owner() == null && !legacy.isLocked() && legacy.canAccess(stranger),
                    "缺 Owner/Locked 的旧档冲压机应视为无主未上锁");
        } finally {
            MunitionsConfig.GUNSMITH_ENABLED.set(prevEnabled);
            MockGameTestPlayers.logout(owner);
            MockGameTestPlayers.logout(stranger);
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        helper.succeed();
    }

    private static BlockHitResult hitAt(BlockPos pos) {
        return new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
    }
}
