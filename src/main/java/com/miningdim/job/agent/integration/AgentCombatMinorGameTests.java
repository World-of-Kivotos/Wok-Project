package com.miningdim.job.agent.integration;

import com.miningdim.core.MiningConstants;
import com.miningdim.economy.EconomyServices;
import com.miningdim.job.agent.AgentBountyConfig;
import com.miningdim.job.agent.AgentEnhancedReward;
import com.miningdim.testutil.ConfigBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * launch/15-combat-minor 特勤干员回归用例 (job-agent-05 / job-agent-06)。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class AgentCombatMinorGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "agent_combat_minor";

    private AgentCombatMinorGameTests() {
    }

    @BeforeBatch(batch = BATCH)
    public static void resetAgentConfig(ServerLevel level) {
        ConfigBaseline.resetToDefaults(
                AgentBountyConfig.ENABLED,
                AgentBountyConfig.ENHANCED_ENABLED,
                AgentBountyConfig.ENHANCED_CREDIT_PER_STAR);
    }

    /** job-agent-05: 加强奖励底值与总开关走 [reward] 配置，默认保持 600/星，关闭时 grantAgentKillBonus 不发信用点。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void enhancedRewardRespectsConfigBaseAndEnabledSwitch(GameTestHelper helper) {
        boolean prevEnabled = AgentBountyConfig.ENHANCED_ENABLED.get();
        long prevBase = AgentBountyConfig.ENHANCED_CREDIT_PER_STAR.get();
        ServerPlayer agent = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            helper.assertTrue(AgentEnhancedReward.CREDIT_BASE_PER_STAR == 600L,
                    "CREDIT_BASE_PER_STAR 常量应保留 600");
            helper.assertTrue(AgentEnhancedReward.extraCreditRaw(1, 5) == 3000L,
                    "默认配置下 L1 5★ 加强奖励应为 3000, 实得 " + AgentEnhancedReward.extraCreditRaw(1, 5));

            AgentBountyConfig.ENHANCED_CREDIT_PER_STAR.set(300L);
            helper.assertTrue(AgentEnhancedReward.extraCreditRaw(1, 5) == 1500L,
                    "底值改为 300 后 L1 5★ 加强奖励应为 1500, 实得 " + AgentEnhancedReward.extraCreditRaw(1, 5));

            AgentBountyConfig.ENHANCED_CREDIT_PER_STAR.set(0L);
            helper.assertTrue(AgentEnhancedReward.extraCreditRaw(1, 5) == 0L,
                    "底值改为 0 后 L1 5★ 加强奖励应为 0, 实得 " + AgentEnhancedReward.extraCreditRaw(1, 5));

            AgentBountyConfig.ENHANCED_CREDIT_PER_STAR.set(600L);
            AgentRewardHandler handler = new AgentRewardHandler();
            long beforeDisabled = EconomyServices.economyService().creditBalance(agent);
            AgentBountyConfig.ENHANCED_ENABLED.set(false);
            handler.grantAgentKillBonus(agent, 5);
            long afterDisabled = EconomyServices.economyService().creditBalance(agent);
            helper.assertTrue(afterDisabled == beforeDisabled,
                    "enhancedEnabled=false 时不得发放加强奖励, delta=" + (afterDisabled - beforeDisabled));

            AgentBountyConfig.ENHANCED_ENABLED.set(true);
            handler.grantAgentKillBonus(agent, 5);
            long afterEnabled = EconomyServices.economyService().creditBalance(agent);
            helper.assertTrue(afterEnabled - afterDisabled == 3000L,
                    "enhancedEnabled=true 时 L1 5★ 应实发 3000 信用点, delta=" + (afterEnabled - afterDisabled));
        } finally {
            AgentBountyConfig.ENHANCED_ENABLED.set(prevEnabled);
            AgentBountyConfig.ENHANCED_CREDIT_PER_STAR.set(prevBase);
            MockGameTestPlayers.logout(agent);
        }
        helper.succeed();
    }
}
