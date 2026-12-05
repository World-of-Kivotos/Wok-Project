package com.miningdim.caseopening;

import com.miningdim.core.MiningConstants;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.BusBuilder;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * server-lifecycle-statics-05: CaseServices 覆盖式注册与 ServerStoppedEvent 解绑回归测试。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class CaseLifecycleMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "case_lifecycle_minor";

    private CaseLifecycleMinorGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void caseServicesAllowsReRegisterAndClearsOnServerStopped(GameTestHelper helper) {
        CaseOpeningService original = CaseServices.isRegistered() ? CaseServices.service() : null;
        helper.assertTrue(original != null, "前置: GameTest 运行期 CaseServices 应已注册");
        MinecraftServer server = helper.getLevel().getServer();
        try {
            // 崩服后若旧绑定残留，二次 register 不得抛出 IllegalStateException。
            CaseServices.register(original);
            CaseServices.register(original);
            helper.assertTrue(CaseServices.service() == original, "覆盖式注册后必须保留最新实例");

            IEventBus localBus = BusBuilder.builder().build();
            localBus.register(new CaseOpeningSystem());
            localBus.post(new ServerStoppingEvent(server));
            helper.assertTrue(CaseServices.isRegistered(),
                    "ServerStoppingEvent 期间 CaseServices 必须保持绑定供在线玩家登出钩子使用");
            localBus.post(new ServerStoppedEvent(server));
            helper.assertFalse(CaseServices.isRegistered(),
                    "ServerStoppedEvent 必须解绑 CaseServices 防止跨存档脏引用");
        } finally {
            CaseServices.register(original);
        }
        helper.succeed();
    }
}
