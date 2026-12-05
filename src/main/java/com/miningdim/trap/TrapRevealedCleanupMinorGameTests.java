package com.miningdim.trap;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/** ops-perf-10: TrapRegistry 揭示缓存支持按玩家登出与按区块重置清理。 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class TrapRevealedCleanupMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "trap_minor";

    private TrapRevealedCleanupMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void logoutAndChunkClearEvictTrapRevealedEntries(GameTestHelper helper) {
        TrapRegistry registry = new TrapRegistry();
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();
        BlockPos inChunk = new BlockPos(16, 40, 32);
        BlockPos otherChunk = new BlockPos(48, 40, 32);
        registry.markRevealed(playerA, inChunk);
        registry.markRevealed(playerA, otherChunk);
        registry.markRevealed(playerB, inChunk);

        int removed = registry.clearRevealedInChunk(new ChunkPos(inChunk));
        helper.assertTrue(removed == 2, "clearRevealedInChunk 应清除该 chunk 内 2 条揭示记录, got " + removed);
        helper.assertFalse(registry.isRevealed(playerA, inChunk), "同 chunk 的 playerA 记录应被清除");
        helper.assertFalse(registry.isRevealed(playerB, inChunk), "同 chunk 的 playerB 记录应被清除");
        helper.assertTrue(registry.isRevealed(playerA, otherChunk), "其他 chunk 的揭示记录应保留");

        registry.forgetPlayer(playerA);
        helper.assertFalse(registry.isRevealed(playerA, otherChunk), "forgetPlayer 应清除该玩家全部揭示记录");

        ServerLevel mining = helper.getLevel().getServer().getLevel(MiningConstants.MINING_LEVEL);
        if (mining != null) {
            ServerPlayer mock = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
            BlockPos pos = new BlockPos(64, 50, 64);
            try {
                TrapRegistry miningReg = TrapRegistry.get(mining);
                miningReg.markRevealed(mock.getUUID(), pos);
                helper.assertTrue(miningReg.isRevealed(mock.getUUID(), pos), "前置: 矿山维度应已记录揭示态");
                MinecraftForge.EVENT_BUS.post(new PlayerEvent.PlayerLoggedOutEvent(mock));
                helper.assertFalse(miningReg.isRevealed(mock.getUUID(), pos),
                        "PlayerLoggedOutEvent 后矿山维度 TrapRegistry 应清理该玩家揭示缓存");
            } finally {
                TrapRegistry.get(mining).forgetPlayer(mock.getUUID());
                MockGameTestPlayers.logout(mock);
            }
        }
        helper.succeed();
    }
}
