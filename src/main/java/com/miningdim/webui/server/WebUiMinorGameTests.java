package com.miningdim.webui.server;

import com.miningdim.core.MiningConstants;
import com.miningdim.core.auth.PlayerLoginGate;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebUI 服务端宿主 Minor 修复回归测试 (launch/19-webui-minor)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class WebUiMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "webui_minor";
    private static final AtomicInteger NONCE = new AtomicInteger(1);

    private WebUiMinorGameTests() {
    }

    /** webui-host-01: 玩家断线后排队的 WebUI 请求必须直接丢弃，不执行 handler、不扣物品、不回执。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void disconnectedPlayerRequestIsDroppedWithoutSideEffectOrResponse(GameTestHelper helper) {
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = (EmbeddedChannel) player.connection.connection.channel();
        channel.outboundMessages().clear();

        String probeAction = "webui.test.disconnected-" + NONCE.getAndIncrement();
        AtomicInteger calls = new AtomicInteger();
        WebUiServerDispatcher.register(probeAction, (sender, payload) -> {
            calls.incrementAndGet();
            return "{}";
        });

        player.getInventory().setItem(0, new ItemStack(Items.DIRT, 1));
        player.disconnect();
        helper.assertTrue(player.hasDisconnected(), "前置: mock 玩家调用 disconnect() 后 hasDisconnected 必须为真");

        try (PlayerLoginGate.ForcedVerdict ignored =
                     PlayerLoginGate.forceVerdictForTest(player.getUUID(), PlayerLoginGate.Verdict.ALLOWED)) {
            WebUiServerDispatcher.dispatchAndRespond(player, 9_900_001L, probeAction, "{}");
            helper.assertTrue(calls.get() == 0,
                    "已断线玩家的请求不得触达 handler, 实得 calls=" + calls.get());
            helper.assertTrue(channel.outboundMessages().isEmpty(),
                    "已断线玩家的请求不得发出下行回执, 实得 " + channel.outboundMessages().size());

            WebUiServerDispatcher.dispatchAndRespond(player, 9_900_002L, "market.place",
                    "{\"slot\":0,\"quantity\":1,\"currency\":\"CREDIT\",\"price\":1}");
            ItemStack slot0 = player.getInventory().getItem(0);
            helper.assertTrue(slot0.is(Items.DIRT) && slot0.getCount() == 1,
                    "已断线玩家发出的 market.place 不得扣除槽位物品, 实得 " + slot0);
            helper.assertTrue(channel.outboundMessages().isEmpty(),
                    "已断线玩家的 market.place 不得发出任何回执, 实得 " + channel.outboundMessages().size());
        }
        helper.succeed();
    }
}
