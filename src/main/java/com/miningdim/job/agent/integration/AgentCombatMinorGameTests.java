package com.miningdim.job.agent.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.miningdim.champion.AffixPool;
import com.miningdim.core.MiningConstants;
import com.miningdim.economy.EconomyConstants;
import com.miningdim.economy.EconomyServices;
import com.miningdim.entry.MiningCapabilities;
import com.miningdim.job.JobId;
import com.miningdim.job.agent.AgentBountyConfig;
import com.miningdim.job.agent.AgentBountyService;
import com.miningdim.job.agent.AgentEnhancedReward;
import com.miningdim.job.agent.BountyBoard;
import com.miningdim.job.agent.BountyDefinition;
import com.miningdim.job.agent.BountyKill;
import com.miningdim.job.agent.BountyProgress;
import com.miningdim.testutil.ConfigBaseline;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.gametest.framework.BeforeBatch;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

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

    /** job-agent-06: 日常悬赏完成、世界 BOSS 讨伐令结算与青辉石补发均发送对应 lang 键系统消息，且中英 lang 键齐全。 */
    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void bountyCompletionWorldBossAndFlushSendTranslatableMessages(GameTestHelper helper) {
        String[] requiredKeys = {
                "message.miningdim.agent.bounty_complete",
                "message.miningdim.agent.world_boss_complete",
                "message.miningdim.agent.bounty_desc.daily",
                "message.miningdim.agent.bounty_desc.weekly",
                "message.miningdim.agent.azure_summary_pending",
                "message.miningdim.agent.azure_flushed",
                "message.miningdim.agent.azure_flushed_partial"
        };
        assertLangKeysNonBlank(helper, "/assets/miningdim/lang/zh_cn.json", requiredKeys);
        assertLangKeysNonBlank(helper, "/assets/miningdim/lang/en_us.json", requiredKeys);

        ServerPlayer agent = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        ServerPlayer flusher = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        try {
            MiningCapabilities.get(agent).orElseThrow().jobProgress(JobId.AGENT).setLevel(10);
            EmbeddedChannel agentCh = (EmbeddedChannel) agent.connection.connection.channel();
            clearOutbound(agentCh);

            // 1. 完成一张日常悬赏 -> 发送 bounty_complete，不额外发 azure_flushed。
            BountyBoard board = AgentBountyService.board(agent);
            BountyProgress first = board.daily().get(0);
            BountyDefinition def = first.definition();
            helper.assertTrue(AgentBountyService.accept(agent, BountyDefinition.Period.DAILY, def.id()).outcome()
                    == BountyBoard.AcceptOutcome.OK, "前提: 应能接取首张日常悬赏");
            BountyKill kill = new BountyKill(10, EnumSet.allOf(AffixPool.class), false, true);
            for (int i = 0; i < def.requiredCount(); i++) {
                AgentBountyService.onQualifiedKill(agent, kill);
            }
            helper.assertTrue(first.claimed(), "前提: 日常悬赏应已完成");
            List<String> dailyKeys = drainChatKeys(agentCh);
            helper.assertTrue(dailyKeys.contains("message.miningdim.agent.bounty_complete"),
                    "日常悬赏完成必须发送 message.miningdim.agent.bounty_complete, 实得=" + dailyKeys);
            helper.assertFalse(dailyKeys.contains("message.miningdim.agent.azure_flushed"),
                    "悬赏完成合并提示不应重复发送 azure_flushed, 实得=" + dailyKeys);

            // 2. 世界 BOSS 讨伐令结算 -> 发送 world_boss_complete，不额外发 azure_flushed。
            helper.assertTrue(AgentBountyService.onWorldBossKill(agent), "前提: L10 已入职干员应能结算讨伐令");
            List<String> bossKeys = drainChatKeys(agentCh);
            helper.assertTrue(bossKeys.contains("message.miningdim.agent.world_boss_complete"),
                    "世界 BOSS 讨伐令必须发送 message.miningdim.agent.world_boss_complete, 实得=" + bossKeys);
            helper.assertFalse(bossKeys.contains("message.miningdim.agent.azure_flushed"),
                    "讨伐令合并提示不应重复发送 azure_flushed, 实得=" + bossKeys);

            // 3. 登录独立补发待领青辉石: 全部补齐发 azure_flushed，撞日上限截断发 azure_flushed_partial。
            EmbeddedChannel flushCh = (EmbeddedChannel) flusher.connection.connection.channel();
            clearOutbound(flushCh);
            BountyBoard flushBoard = AgentBountyService.board(flusher);
            flushBoard.addPendingAzure(2L);
            AgentBountyService.flushPendingAzure(flusher);
            List<String> fullFlushKeys = drainChatKeys(flushCh);
            helper.assertTrue(fullFlushKeys.contains("message.miningdim.agent.azure_flushed"),
                    "全额补发青辉石必须发送 message.miningdim.agent.azure_flushed, 实得=" + fullFlushKeys);

            flushBoard.addPendingAzure(EconomyConstants.AZURE_DAILY_FAUCET_CAP + 5L);
            AgentBountyService.flushPendingAzure(flusher);
            List<String> partialFlushKeys = drainChatKeys(flushCh);
            helper.assertTrue(partialFlushKeys.contains("message.miningdim.agent.azure_flushed_partial"),
                    "部分补发青辉石必须发送 message.miningdim.agent.azure_flushed_partial, 实得=" + partialFlushKeys);
        } finally {
            MockGameTestPlayers.logout(agent);
            MockGameTestPlayers.logout(flusher);
        }
        helper.succeed();
    }

    private static void clearOutbound(EmbeddedChannel channel) {
        while (channel.readOutbound() != null) {
            // 清空登录阶段积压封包。
        }
    }

    private static List<String> drainChatKeys(EmbeddedChannel channel) {
        List<String> keys = new ArrayList<>();
        Object outbound;
        while ((outbound = channel.readOutbound()) != null) {
            if (outbound instanceof ClientboundSystemChatPacket pkt) {
                collectKeys(pkt.content(), keys);
            }
        }
        return keys;
    }

    private static void collectKeys(Component component, List<String> out) {
        if (component.getContents() instanceof TranslatableContents tc) {
            out.add(tc.getKey());
            for (Object arg : tc.getArgs()) {
                if (arg instanceof Component argComp) {
                    collectKeys(argComp, out);
                }
            }
        }
        for (Component sibling : component.getSiblings()) {
            collectKeys(sibling, out);
        }
    }

    private static void assertLangKeysNonBlank(GameTestHelper helper, String resourcePath, String[] keys) {
        try (InputStream in = AgentCombatMinorGameTests.class.getResourceAsStream(resourcePath)) {
            helper.assertTrue(in != null, "缺少语言文件: " + resourcePath);
            try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                for (String key : keys) {
                    JsonElement el = obj.get(key);
                    helper.assertTrue(el != null && el.isJsonPrimitive() && !el.getAsString().isBlank(),
                            resourcePath + " 缺少或为空的键: " + key);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("读取语言文件失败: " + resourcePath, e);
        }
    }
}
