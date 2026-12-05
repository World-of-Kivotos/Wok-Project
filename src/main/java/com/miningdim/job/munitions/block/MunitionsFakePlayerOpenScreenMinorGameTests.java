package com.miningdim.job.munitions.block;

import com.miningdim.core.MiningConstants;
import com.miningdim.job.IJobService;
import com.miningdim.job.JobId;
import com.miningdim.job.JobServices;
import com.miningdim.job.munitions.ModMunitionsBlocks;
import com.miningdim.job.munitions.MunitionsCaliber;
import com.miningdim.job.munitions.MunitionsConfig;
import com.miningdim.job.munitions.MunitionsLevels;
import com.miningdim.testutil.MockGameTestPlayers;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.common.util.FakePlayerFactory;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Proxy;
import java.util.UUID;

/** automation-create-bypass-03: 机器 GUI 方块 openScreen 排除 FakePlayer (含同 UUID 台主假玩家)。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MunitionsFakePlayerOpenScreenMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "munitions_minor_fake_player";

    private MunitionsFakePlayerOpenScreenMinorGameTests() {
    }

    @BeforeBatch(batch = BATCH)
    public static void ensureConfig(ServerLevel level) {
        MunitionsConfig.ensureLoadedForTest();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void fakePlayerWithOwnerUuidCannotOpenMunitionsBenchOrResetCaliber(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos mainPos = helper.absolutePos(new BlockPos(1, 2, 1));
        MunitionsBenchBlock bench = (MunitionsBenchBlock) ModMunitionsBlocks.MUNITIONS_BENCH.get();
        BlockState mainState = bench.defaultBlockState()
                .setValue(MunitionsBenchBlock.FACING, Direction.NORTH)
                .setValue(MunitionsBenchBlock.PART, MunitionsBenchBlock.Part.MAIN)
                .setValue(MunitionsBenchBlock.LAYOUT, MunitionsBenchBlock.Layout.WIDE)
                .setValue(MunitionsBenchBlock.ACTIVE, false);
        level.setBlock(mainPos, mainState, Block.UPDATE_ALL);
        bench.setPlacedBy(level, mainPos, mainState, null, ItemStack.EMPTY);

        ServerPlayer owner = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        UUID ownerId = owner.getUUID();
        IJobService prevJob = JobServices.jobService();
        IJobService stubJob = (IJobService) Proxy.newProxyInstance(
                IJobService.class.getClassLoader(),
                new Class<?>[]{IJobService.class},
                (proxy, method, args) -> {
                    if ("level".equals(method.getName()) && args != null && args.length == 2
                            && args[1] == JobId.MUNITIONS) {
                        return (args[0] instanceof FakePlayer) ? 1 : 5;
                    }
                    return method.invoke(prevJob, args);
                });
        JobServices.registerJobService(stubJob);
        try {
            MunitionsBenchBlockEntity be = (MunitionsBenchBlockEntity) level.getBlockEntity(mainPos);
            helper.assertTrue(be != null, "军火台主格必须存在 BlockEntity");
            be.setOwner(ownerId);
            helper.assertTrue(MunitionsLevels.munitionsLevel(owner) >= MunitionsCaliber.RIFLE.unlockLevel(),
                    "前置: 真人台主应已解锁步枪口径");
            helper.assertTrue(be.trySelectCaliber(MunitionsCaliber.RIFLE, owner),
                    "前置: 真人台主应能选中 RIFLE 口径");
            int bufferedBefore = be.bufferedRounds();

            FakePlayer fake = FakePlayerFactory.get(level, new GameProfile(ownerId, "fake_bench_owner"));
            helper.assertTrue(MunitionsLevels.munitionsLevel(fake) == 1,
                    "前置: 同 UUID FakePlayer 应呈现空白 L1 capability");
            BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(mainPos), Direction.UP, mainPos, false);
            InteractionResult result = mainState.use(level, fake, InteractionHand.MAIN_HAND, hit);

            helper.assertTrue(result == InteractionResult.PASS,
                    "FakePlayer 右键军火台应返回 PASS, got " + result);
            helper.assertTrue(fake.containerMenu == fake.inventoryMenu,
                    "FakePlayer 右键军火台后 containerMenu 必须保持 inventoryMenu");
            helper.assertTrue(be.selectedCaliber() == MunitionsCaliber.RIFLE,
                    "FakePlayer 右键军火台不得清空或改动台主选中的口径, got " + be.selectedCaliber());
            helper.assertTrue(be.bufferedRounds() == bufferedBefore,
                    "FakePlayer 右键军火台不得改动 bufferedRounds, got " + be.bufferedRounds());
        } finally {
            JobServices.registerJobService(prevJob);
            MockGameTestPlayers.logout(owner);
            level.setBlock(mainPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
        }
        helper.succeed();
    }
}
