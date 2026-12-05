package com.miningdim.economy;

import com.miningdim.store.MiningStoreException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 货币总量 (M0) 与 {@code economy_journal} 逐笔流水的只读聚合查询。
 *
 * <p>统计窗口按 UTC 0 点起算，与 {@link AbuseGuard#currentPlayerDayStamp()} 共享同一翻日口径：
 * {@code days = 1} 表示今日 UTC 00:00:00.000 起至今，{@code days = N} 表示含今日在内的近 N 个
 * UTC 自然日。老存档升级前既有的余额不回填流水，因此全服 M0 始终直接汇总 {@code wallets} 表。
 */
public final class EconomyJournalQueries {

    static final int MIN_DAYS = 1;
    static final int MAX_DAYS = 90;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    private EconomyJournalQueries() {
    }

    /** 全服当前货币总量 (M0) 快照，直接来自 {@code wallets}。 */
    public record MoneySupply(long creditTotal, long azureTotal, long walletCount) {
    }

    /** 单个 {@code (reason, currency)} 分组的笔数与净变动 ({@code SUM(delta)})。 */
    public record ReasonSummary(String reason, String currency, long entryCount, long netDelta) {
    }

    /** {@code /economy stats [days]} 的完整只读快照。 */
    public record StatsSnapshot(int days, long sinceEpochMillis, MoneySupply supply, List<ReasonSummary> byReason) {
    }

    /** 根据 UTC epochDay 与天数计算窗口起点毫秒时间戳（含）。 */
    public static long utcWindowStartMillis(long todayEpochDay, int days) {
        if (days < MIN_DAYS || days > MAX_DAYS) {
            throw new IllegalArgumentException("days must be within [" + MIN_DAYS + ", " + MAX_DAYS + "], got " + days);
        }
        return (todayEpochDay - (days - 1L)) * MILLIS_PER_DAY;
    }

    /** 汇总 {@code wallets} 表的当前全服 M0。 */
    public static MoneySupply queryMoneySupply(Connection conn) {
        Objects.requireNonNull(conn, "conn");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(SUM(credit), 0), COALESCE(SUM(azure), 0), COUNT(*) FROM wallets");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return new MoneySupply(0L, 0L, 0L);
            }
            return new MoneySupply(rs.getLong(1), rs.getLong(2), rs.getLong(3));
        } catch (SQLException e) {
            throw new MiningStoreException("查询全服 M0 货币总量失败", e);
        }
    }

    /** 按 {@code (reason, currency)} 聚合 {@code created_at >= sinceEpochMillis} 的流水笔数与净变动。 */
    public static List<ReasonSummary> queryByReasonSince(Connection conn, long sinceEpochMillis) {
        Objects.requireNonNull(conn, "conn");
        List<ReasonSummary> rows = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT reason, currency, COUNT(*), COALESCE(SUM(delta), 0) "
                        + "FROM economy_journal WHERE created_at >= ? "
                        + "GROUP BY reason, currency ORDER BY reason ASC, currency ASC")) {
            ps.setLong(1, sinceEpochMillis);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ReasonSummary(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)));
                }
            }
        } catch (SQLException e) {
            throw new MiningStoreException("聚合查询货币流水失败", e);
        }
        return List.copyOf(rows);
    }

    /** 一次性读取全服 M0 与近 {@code days} 个 UTC 自然日的按 reason 汇总。 */
    public static StatsSnapshot queryStats(Connection conn, long todayEpochDay, int days) {
        long since = utcWindowStartMillis(todayEpochDay, days);
        return new StatsSnapshot(days, since, queryMoneySupply(conn), queryByReasonSince(conn, since));
    }
}
