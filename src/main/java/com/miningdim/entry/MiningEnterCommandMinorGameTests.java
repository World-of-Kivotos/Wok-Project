package com.miningdim.entry;

import com.miningdim.core.MiningConstants;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * player-journey-08: /mining enter 同步门控拒绝时返回 0、不发 enter.requested，并带矿工等级门槛与当前等级。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class MiningEnterCommandMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "mining_enter_cmd_minor";

    private MiningEnterCommandMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void miningEnterRejectsLowMinerLevelWithoutRequestedMessage(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = (EmbeddedChannel) player.connection.connection.channel();
        channel.outboundMessages().clear();
        try {
            int result = server.getCommands().getDispatcher().execute(
                    "mining enter medium", player.createCommandSourceStack());
            helper.assertTrue(result == 0,
                    "L1 玩家执行 /mining enter medium 必须返回 0, 实得 " + result);

            List<TranslatableContents> messages = new ArrayList<>();
            for (Object pkt : channel.outboundMessages()) {
                if (pkt instanceof ClientboundSystemChatPacket chat) {
                    collectTranslatables(chat.content(), messages);
                }
            }
            boolean sawRequested = messages.stream()
                    .anyMatch(tc -> "message.miningdim.enter.requested".equals(tc.getKey()));
            helper.assertFalse(sawRequested, "门控被拒时绝不得发送 message.miningdim.enter.requested");

            TranslatableContents detail = messages.stream()
                    .filter(tc -> "message.miningdim.gate.level_too_low_detail".equals(tc.getKey()))
                    .findFirst()
                    .orElse(null);
            helper.assertTrue(detail != null && detail.getArgs().length == 2
                            && "4".equals(String.valueOf(detail.getArgs()[0]))
                            && "1".equals(String.valueOf(detail.getArgs()[1])),
                    "失败提示必须为 level_too_low_detail(4, 1), 实得 " + messages);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new AssertionError("unexpected command syntax error", e);
        } finally {
            server.getPlayerList().remove(player);
        }
        helper.succeed();
    }

    private static void collectTranslatables(Component c, List<TranslatableContents> out) {
        if (c.getContents() instanceof TranslatableContents tc) {
            out.add(tc);
        }
        for (Component sibling : c.getSiblings()) {
            collectTranslatables(sibling, out);
        }
    }
}
