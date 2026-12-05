package com.miningdim.economy;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 玩家反滥用运行态 ({@link PlayerAbuseState}) 的独立世界级 {@link SavedData} 持久层 (economy-market-12)。
 *
 * 复用 {@link PlayerAbuseState#save()}/{@link PlayerAbuseState#load(CompoundTag)}，落盘在主世界
 * {@code data/miningdim_player_abuse_state.dat}，不改 SQLite 账本与历史迁移 (避开厨师堆叠对
 * {@code SqliteEconomyLedger} 的占用)；老存档缺该文件或缺 {@code players} 键时自然以空表起步 (守 D3 兼容)。
 */
final class PlayerAbuseStateData extends SavedData {

    private static final Logger LOGGER = LoggerFactory.getLogger("miningdim/economy");
    private static final String DATA_NAME = "miningdim_player_abuse_state";
    private static final String K_PLAYERS = "players";

    private final Map<UUID, PlayerAbuseState> states = new ConcurrentHashMap<>();

    static PlayerAbuseStateData get(ServerLevel overworld) {
        return overworld.getDataStorage().computeIfAbsent(
                PlayerAbuseStateData::load, PlayerAbuseStateData::new, DATA_NAME);
    }

    PlayerAbuseState stateOf(UUID playerId) {
        return states.computeIfAbsent(playerId, id -> {
            PlayerAbuseState created = new PlayerAbuseState();
            created.attachDirtyCallback(this::setDirty);
            return created;
        });
    }

    void importIfAbsent(UUID playerId, PlayerAbuseState existing) {
        if (states.putIfAbsent(playerId, existing) == null) {
            existing.attachDirtyCallback(this::setDirty);
            setDirty();
        }
    }

    void remove(UUID playerId) {
        if (states.remove(playerId) != null) {
            setDirty();
        }
    }

    @Override
    public CompoundTag save(CompoundTag root) {
        CompoundTag players = new CompoundTag();
        for (Map.Entry<UUID, PlayerAbuseState> entry : states.entrySet()) {
            players.put(entry.getKey().toString(), entry.getValue().save());
        }
        root.put(K_PLAYERS, players);
        return root;
    }

    static PlayerAbuseStateData load(CompoundTag root) {
        PlayerAbuseStateData data = new PlayerAbuseStateData();
        if (!root.contains(K_PLAYERS, Tag.TAG_COMPOUND)) {
            return data;
        }
        CompoundTag players = root.getCompound(K_PLAYERS);
        for (String key : players.getAllKeys()) {
            if (!players.contains(key, Tag.TAG_COMPOUND)) {
                continue;
            }
            UUID playerId;
            try {
                playerId = UUID.fromString(key);
            } catch (IllegalArgumentException e) {
                LOGGER.warn("[miningdim] ignoring invalid player UUID '{}' in {}", key, DATA_NAME);
                continue;
            }
            PlayerAbuseState state = PlayerAbuseState.load(players.getCompound(key));
            state.attachDirtyCallback(data::setDirty);
            data.states.put(playerId, state);
        }
        return data;
    }
}
