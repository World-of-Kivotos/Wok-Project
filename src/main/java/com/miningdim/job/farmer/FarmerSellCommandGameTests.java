package com.miningdim.job.farmer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.miningdim.core.MiningConstants;
import com.miningdim.economy.AbuseGuard;
import com.miningdim.economy.EconomyService;
import com.miningdim.economy.EconomyServices;
import com.miningdim.economy.IEconomyService;
import com.miningdim.economy.PlayerAbuseState;
import com.miningdim.economy.SqliteEconomyLedger;
import com.miningdim.entry.MiningCapabilities;
import com.miningdim.job.JobId;
import com.miningdim.job.farmer.item.FarmerItems;
import com.miningdim.testutil.MockGameTestPlayers;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * job-farmer-stacking-14 独立回归用例（避免与保鲜/粮仓堆叠占用的 {@code FarmerGameTests} 重叠）。
 * 验证 {@code /farmer sell <amount>} 的四条反馈均走 {@code Component.translatable}，且中英文 lang 文件均含对应四键。
 */
@GameTestHolder(MiningConstants.MODID)
@PrefixGameTestTemplate(false)
public final class FarmerSellCommandGameTests {

    private static final String EMPTY = "empty";
    private static final String BATCH = "farmer_sell_command";
    private static final String KEY_OFFLINE = "message.miningdim.farmer.sell_offline";
    private static final String KEY_BELOW_MASTERY = "message.miningdim.farmer.sell_below_mastery";
    private static final String KEY_NOTHING = "message.miningdim.farmer.sell_nothing";
    private static final String KEY_DONE = "message.miningdim.farmer.sell_done";

    private FarmerSellCommandGameTests() {
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerSellCommandUsesTranslatableFeedbackForAllFourOutcomes(GameTestHelper helper) {
        MinecraftServer server = helper.getLevel().getServer();
        ServerPlayer player = MockGameTestPlayers.makeMockServerPlayerWithChannel(helper);
        EmbeddedChannel channel = (EmbeddedChannel) player.connection.connection.channel();
        IEconomyService previousEconomy = EconomyServices.isRegistered() ? EconomyServices.economyService() : null;
        Map<UUID, PlayerAbuseState> states = new HashMap<>();
        EconomyService testEconomy = new EconomyService(
                SqliteEconomyLedger.openInMemory(),
                new AbuseGuard(),
                id -> states.computeIfAbsent(id, ignored -> new PlayerAbuseState()));

        try {
            player.getInventory().clearContent();
            drainTranslatables(channel);

            // 1) 经济离线分支 -> sell_offline
            EconomyServices.reset();
            server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), "farmer sell 1");
            List<TranslatableContents> offlineMsgs = drainTranslatables(channel);
            helper.assertTrue(findByKey(offlineMsgs, KEY_OFFLINE) != null,
                    "经济离线时 /farmer sell 必须返回 translatable " + KEY_OFFLINE + ", 实得 " + keysOf(offlineMsgs));

            // 2) 农夫精通等级不足分支 -> sell_below_mastery (携带 SELL_MIN_MASTERY_LEVEL 参数)
            EconomyServices.registerEconomyService(testEconomy);
            setFarmerLevel(player, 1);
            server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), "farmer sell 1");
            List<TranslatableContents> masteryMsgs = drainTranslatables(channel);
            TranslatableContents masteryMsg = findByKey(masteryMsgs, KEY_BELOW_MASTERY);
            helper.assertTrue(masteryMsg != null
                            && masteryMsg.getArgs().length == 1
                            && masteryMsg.getArgs()[0] instanceof Integer req
                            && req == FarmerConstants.SELL_MIN_MASTERY_LEVEL,
                    "等级不足时 /farmer sell 必须返回 " + KEY_BELOW_MASTERY + " 且参数为 "
                            + FarmerConstants.SELL_MIN_MASTERY_LEVEL + ", 实得 " + keysOf(masteryMsgs));

            // 3) 背包无农夫小麦分支 -> sell_nothing
            setFarmerLevel(player, FarmerConstants.SELL_MIN_MASTERY_LEVEL);
            server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), "farmer sell 1");
            List<TranslatableContents> nothingMsgs = drainTranslatables(channel);
            helper.assertTrue(findByKey(nothingMsgs, KEY_NOTHING) != null,
                    "无可售小麦时 /farmer sell 必须返回 " + KEY_NOTHING + ", 实得 " + keysOf(nothingMsgs));

            // 4) 成功出售分支 -> sell_done (携带 soldCount 与 creditsGranted 参数)
            player.getInventory().setItem(0, new ItemStack(FarmerItems.FARMER_WHEAT.get(), 2));
            long balanceBefore = testEconomy.creditBalance(player);
            server.getCommands().performPrefixedCommand(player.createCommandSourceStack(), "farmer sell 2");
            long granted = testEconomy.creditBalance(player) - balanceBefore;
            List<TranslatableContents> doneMsgs = drainTranslatables(channel);
            TranslatableContents doneMsg = findByKey(doneMsgs, KEY_DONE);
            helper.assertTrue(doneMsg != null
                            && doneMsg.getArgs().length == 2
                            && doneMsg.getArgs()[0] instanceof Integer sold
                            && sold == 2
                            && doneMsg.getArgs()[1] instanceof Long credits
                            && credits == granted,
                    "成功出售时 /farmer sell 必须返回 " + KEY_DONE + " 且参数为 (2, " + granted
                            + "), 实得 " + keysOf(doneMsgs));
        } finally {
            drainTranslatables(channel);
            player.getInventory().clearContent();
            if (previousEconomy == null) {
                EconomyServices.reset();
            } else {
                EconomyServices.registerEconomyService(previousEconomy);
            }
            server.getPlayerList().remove(player);
        }
        helper.succeed();
    }

    @GameTest(templateNamespace = MiningConstants.MODID, template = EMPTY, batch = BATCH)
    public static void farmerSellLangKeysExistInBothLocales(GameTestHelper helper) {
        String[] locales = {
                "/assets/miningdim/lang/zh_cn.json",
                "/assets/miningdim/lang/en_us.json"
        };
        String[] requiredKeys = {KEY_OFFLINE, KEY_BELOW_MASTERY, KEY_NOTHING, KEY_DONE};
        for (String path : locales) {
            JsonObject json = loadLangJson(path);
            for (String key : requiredKeys) {
                JsonElement el = json.get(key);
                helper.assertTrue(el != null && el.isJsonPrimitive() && !el.getAsString().isBlank(),
                        path + " 缺少非空翻译键: " + key);
            }
        }
        helper.succeed();
    }

    private static JsonObject loadLangJson(String resourcePath) {
        try (InputStream stream = FarmerSellCommandGameTests.class.getResourceAsStream(resourcePath)) {
            if (stream == null) {
                throw new IllegalStateException("missing lang resource: " + resourcePath);
            }
            try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        } catch (IOException ex) {
            throw new IllegalStateException("failed to read lang resource: " + resourcePath, ex);
        }
    }

    private static void setFarmerLevel(ServerPlayer player, int level) {
        MiningCapabilities.get(player)
                .orElseThrow(() -> new IllegalStateException("mock player has no mining capability"))
                .jobProgress(JobId.FARMER)
                .setLevel(level);
    }

    private static List<TranslatableContents> drainTranslatables(EmbeddedChannel channel) {
        List<TranslatableContents> out = new ArrayList<>();
        Object outbound;
        while ((outbound = channel.readOutbound()) != null) {
            try {
                if (outbound instanceof ClientboundSystemChatPacket pkt) {
                    collectTranslatables(pkt.content(), out);
                }
            } finally {
                ReferenceCountUtil.release(outbound);
            }
        }
        return out;
    }

    private static void collectTranslatables(Component component, List<TranslatableContents> out) {
        if (component.getContents() instanceof TranslatableContents tc) {
            out.add(tc);
        }
        for (Component sibling : component.getSiblings()) {
            collectTranslatables(sibling, out);
        }
    }

    private static TranslatableContents findByKey(List<TranslatableContents> list, String key) {
        for (TranslatableContents tc : list) {
            if (key.equals(tc.getKey())) {
                return tc;
            }
        }
        return null;
    }

    private static List<String> keysOf(List<TranslatableContents> list) {
        List<String> keys = new ArrayList<>(list.size());
        for (TranslatableContents tc : list) {
            keys.add(tc.getKey());
        }
        return keys;
    }
}
