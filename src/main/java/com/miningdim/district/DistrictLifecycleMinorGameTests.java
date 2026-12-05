package com.miningdim.district;

import com.miningdim.core.MiningConstants;
import com.miningdim.district.core.SeenPlayer;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.BusBuilder;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * server-lifecycle-statics-05: 关服 ServerStoppingEvent 不提前清 DistrictServices，
 * 保证随后触发的 PlayerLoggedOutEvent 正常刷新 last_seen；真正解绑发生在 ServerStoppedEvent。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class DistrictLifecycleMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "district_lifecycle_minor";

    private DistrictLifecycleMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void districtLogoutUpdatesLastSeenAfterServerStoppingAndResetsOnStopped(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try (DistrictTestEnv env = DistrictTestEnv.open()) {
            long loginAt = env.clock.get();
            env.repo.upsertSeenOnLogin(player.getUUID(), player.getGameProfile().getName(), loginAt);
            env.advance(60_000L);
            long expectedLogoutAt = env.clock.get();

            DistrictSystem system = new DistrictSystem();
            IEventBus localBus = BusBuilder.builder().build();
            localBus.register(system);

            // Forge 真实关服顺序: ServerStoppingEvent -> stopServer() 派发 PlayerLoggedOutEvent -> ServerStoppedEvent。
            localBus.post(new ServerStoppingEvent(server));
            helper.assertTrue(DistrictServices.isRegistered(),
                    "ServerStoppingEvent 后 DistrictServices 必须保持注册，避免跳过在线玩家登出记账");

            localBus.post(new PlayerEvent.PlayerLoggedOutEvent(player));
            SeenPlayer seen = env.repo.seenByUuid(player.getUUID()).orElse(null);
            helper.assertTrue(seen != null && seen.lastSeenAt() == expectedLogoutAt,
                    "关服登出事件必须将 last_seen 刷新为 " + expectedLogoutAt + ", 实得 " + seen);

            localBus.post(new ServerStoppedEvent(server));
            helper.assertFalse(DistrictServices.isRegistered(),
                    "ServerStoppedEvent 后 DistrictServices 必须已解绑");
        }
        helper.succeed();
    }
}
