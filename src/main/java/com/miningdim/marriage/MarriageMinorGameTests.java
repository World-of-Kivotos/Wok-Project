package com.miningdim.marriage;

import com.google.gson.JsonObject;
import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.UUID;

/**
 * 婚姻模块 Minor 修复回归测试 (launch/19-webui-minor, net-trust-06)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MarriageMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "marriage_minor";

    private MarriageMinorGameTests() {
    }

    /** net-trust-06: 同一 proposer -> target 重复求婚保持幂等，不向目标重复发送 propose.received。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void duplicateProposalToSameTargetIsIdempotentAndDoesNotSpam(GameTestHelper helper) {
        MarriageProposals table = new MarriageProposals();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();

        helper.assertTrue(table.propose(a, b), "首次向目标 B 求婚必须返回 true");
        helper.assertFalse(table.propose(a, b), "同一目标 B 重复求婚必须返回 false (幂等去重)");
        helper.assertTrue(table.accept(a, b), "接受后应标记为 accepted");
        helper.assertFalse(table.propose(a, b), "已被接受的同一意向重复求婚仍返回 false");
        helper.assertTrue(table.isAccepted(a, b), "重复求婚不得重置已接受态");
        helper.assertTrue(table.propose(a, c), "改向新目标 C 求婚必须返回 true 并覆盖旧意向");
        helper.assertTrue(c.equals(table.targetOf(a)), "改向后 targetOf 应为 C");
        helper.assertTrue(table.propose(a, b), "改回目标 B 时旧意向已变，应返回 true");

        ServerPlayer one = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer two = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        String sharedName = one.getGameProfile().getName();
        var players = helper.getLevel().getServer().getPlayerList().getPlayers();
        boolean addedOne = !players.contains(one);
        boolean addedTwo = !players.contains(two);
        if (addedOne) {
            players.add(one);
        }
        if (addedTwo) {
            players.add(two);
        }
        ServerPlayer target = helper.getLevel().getServer().getPlayerList().getPlayerByName(sharedName);
        helper.assertTrue(target != null, "在线玩家列表必须能解析目标名: " + sharedName);
        ServerPlayer proposer = target.getUUID().equals(one.getUUID()) ? two : one;
        EmbeddedChannel targetChannel = (EmbeddedChannel) target.connection.connection.channel();
        targetChannel.outboundMessages().clear();

        MarriageProposals shared = MarriageWebUiActions.proposals();
        shared.clearInvolving(proposer.getUUID());
        shared.clearInvolving(target.getUUID());
        try {
            JsonObject payload = new JsonObject();
            payload.addProperty("targetName", sharedName);
            MarriageWebUiActions.PROPOSE.handle(proposer, payload);
            MarriageWebUiActions.PROPOSE.handle(proposer, payload);

            int receivedCount = 0;
            for (Object msg : targetChannel.outboundMessages()) {
                if (msg instanceof ClientboundSystemChatPacket pkt
                        && pkt.content().getContents() instanceof TranslatableContents tc
                        && "message.miningdim.marriage.propose.received".equals(tc.getKey())) {
                    receivedCount++;
                }
            }
            helper.assertTrue(receivedCount == 1,
                    "对同一目标连续 propose 两次，目标只应收到 1 条 propose.received, 实得 " + receivedCount);
        } finally {
            shared.clearInvolving(proposer.getUUID());
            shared.clearInvolving(target.getUUID());
            if (addedOne) {
                players.remove(one);
            }
            if (addedTwo) {
                players.remove(two);
            }
        }
        helper.succeed();
    }
}
