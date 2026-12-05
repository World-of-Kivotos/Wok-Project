package com.miningdim.economy;

import com.miningdim.economy.EconomyConstants.HighValueOre;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 货币门面接口 (JobFramework_Shared_Foundation_DesignSpec 第三章 DECIDED 接口 + 经济文档 0.3/1.1/8.1)。
 *
 * 归属 economy 包 (实现手册 "约定 4" 建议: 货币门面落 economy 包而非 core, 避免 core 反向依赖子系统类型;
 * 与 {@link Currency}/{@link EconomyException} 同包内聚)。职业子系统按接口取用, 不 import 经济实现类
 * (模块化铁律 2)。跨职业扣费一律走 {@link #tryCharge} (扣信用点余额), 不再复用 {@code AbuseGuard.chargeItem}
 * (那扣物理物品, 是语义错位; 框架 spec 第三章明确)。塔罗买卡包 / 结婚典礼 / 矿山重置 / 军火商工费均走本接口。
 *
 * 服务端权威 (经济文档 0.3-44): 余额账本是 {@link EconomyWalletData}(SavedData), 仅服务端存在。故全部玩家
 * 形参收紧为 {@link ServerPlayer} (与框架 spec keyMembers 及下游实际调用一致), 从类型上杜绝逻辑客户端侧
 * 误调用权威账本 —— 客户端也持 Player 实例, 若形参放宽到 Player 即开了客户端误用入口。
 *
 * 双货币 (经济文档 一/1.2): {@link Currency#CREDIT} 信用点 (基础货币) / {@link Currency#AZURE} 青辉石
 * (高级货币, 硬绑定不可转移)。本货币层只做"系统扣费 (sink) / 系统入账 (faucet) / 原子余额变更"。
 *
 * 反洗钱边界 (经济文档 0.3-3/0.3-45/0.3-46): 本接口刻意不提供玩家间 P2P 转移方法。信用点"不可自由
 * 赠予/丢传", 玩家间转移只能经收手续费 + 落流水审计的跳蚤/交易通道。该通道属 PostgreSQL 交易层职责
 * (经济文档 0.3-45), 内部强制收手续费 + 落流水 + 偏离校验后, 才回调本层的原子 {@link #tryCharge} /
 * {@link #grant} 做余额变更。若把 P2P 方法落在本 SavedData 余额门面上, 任何实现者都能 from 扣 to 加,
 * 零手续费零流水 —— 这正是文档要堵死的洗钱后门, 故不在此出现。
 *
 * 异常纪律: 余额不足由 {@link #tryCharge} 返 false (事务安全, 不扣); 非法金额 / 入账溢出由实现抛
 * {@link EconomyException} 自然冒泡 (业务层不生吞, 见框架 spec 第三章)。
 */
public interface IEconomyService {

    /**
     * 把 body 内的全部经济写入合并进单个事务并返回其结果; 已在事务中则并入外层。
     *
     * 这是"扣钱 + 发资产"能落在同一个提交里的唯一入口: 市场与开箱的资产表已与钱包同库同连接, 只要调用方
     * 把两侧写入裹进本方法, 崩溃就只会落在"两边都没发生"或"两边都发生"上。
     *
     * 默认实现直接执行 body: 无持久层的测试替身没有事务可言, 强行要求它们实现只会产出空壳。
     */
    default <T> T inTransaction(Supplier<T> body) {
        return body.get();
    }

    /**
     * 登记一个在当前经济事务提交之后才执行的动作: 调用方在 {@link #inTransaction} 里 (或在并入的更外层事务里) 登记,
     * 最外层提交后执行, 回滚则丢弃; 不在事务中时立即执行。用来在"扣钱 + 发资产"真正落盘之后再向别的模块广播结果,
     * 广播不能早于提交, 否则听众会看到随后被回滚的交易。
     *
     * 默认实现立即执行, 理由同 {@link #inTransaction}: 无持久层的测试替身没有事务可等。
     */
    default void afterCommit(Runnable action) {
        action.run();
    }

    /** 某玩家信用点余额 (服务端权威)。 */
    long creditBalance(ServerPlayer player);

    /** 某玩家青辉石余额 (服务端权威)。 */
    long heartstoneBalance(ServerPlayer player);

    /**
     * 事务安全扣费 (sink): 余额足则扣并返 true, 不足则不扣返 false (框架 spec 第三章; 先校验后扣杜绝双花)。
     *
     * @param amount 扣费量 (必须 &gt; 0; 非法金额由实现抛 {@link EconomyException} Reason
     *               {@link EconomyException.Reason#ILLEGAL_AMOUNT})
     * @return 余额足扣成功返 true; 余额不足不扣返 false
     */
    boolean tryCharge(ServerPlayer player, Currency currency, long amount);

    /**
     * 以 (domain, operationId) 幂等地一次扣除信用点与青辉石。首次成功返 CHARGED；余额不足返 NONE 且两币均
     * 不动；重放返回已持久化状态且不再次扣款。同一 operationId 不得换业务域、玩家或金额复用。
     * CHEF_FRYER 域是单信用点费用：必须 creditAmount > 0 且 azureAmount = 0；其余域仍要求两币均 > 0。
     * 免费制作应跳过本方法，不能用 0/0 创建账本记录。
     *
     * domain 必传：operationId 由业务侧提供（开箱的甚至由客户端提交），只按 (玩家, operationId) 幂等会让
     * 不同业务互相串号 —— 一笔业务的已付款事实被另一笔当作自己的付款凭据，从而跳过扣款。
     */
    default EconomyOperationStatus tryChargeBundle(EconomyOperationDomain domain, ServerPlayer player,
                                                    UUID operationId, long creditAmount, long azureAmount) {
        throw new UnsupportedOperationException("This economy service does not support persistent bundle charges");
    }

    /** 按业务域与玩家 UUID 查询扣款状态（含炸锅单信用点），供玩家离线或服务启动时恢复 Saga。 */
    default EconomyOperationStatus operationStatus(EconomyOperationDomain domain, UUID playerId, UUID operationId) {
        throw new UnsupportedOperationException("This economy service does not support persistent bundle charges");
    }

    /** 幂等地把 CHARGED 标为 COMPLETED；不存在或不属于该域返 NONE，已退款返 REFUNDED。 */
    default EconomyOperationStatus completeBundle(EconomyOperationDomain domain, UUID playerId, UUID operationId) {
        throw new UnsupportedOperationException("This economy service does not support persistent bundle charges");
    }

    /** 幂等退款并标为 REFUNDED；CHEF_FRYER 只退信用点，其余域退双币；不存在或不属于该域返 NONE，已完成返 COMPLETED。 */
    default EconomyOperationStatus refundBundle(EconomyOperationDomain domain, UUID playerId, UUID operationId) {
        throw new UnsupportedOperationException("This economy service does not support persistent bundle charges");
    }

    /**
     * 系统入账 (faucet: 任务/刷怪/卖矿卖菜 / 职业产出的货币奖励)。
     *
     * 溢出契约 (经济文档 7.3 M0 货币总量统计防脏数据击穿): faucet 是最大货币注入口, long 累加无上界
     * 校验在长期运营/潜在刷钱 bug 下可能回绕为负击穿 M0 统计。故入账后余额若超 {@link Long#MAX_VALUE},
     * 实现必须用 {@link Math#addExact} 检出并抛 {@link EconomyException} Reason
     * {@link EconomyException.Reason#BALANCE_OVERFLOW} 自然冒泡 (与 {@link #tryCharge} 的 amount&lt;=0 抛
     * {@link EconomyException.Reason#ILLEGAL_AMOUNT} 同纪律), 不静默回绕。
     *
     * @param amount 入账量 (必须 &gt; 0; 非法金额抛 {@link EconomyException.Reason#ILLEGAL_AMOUNT})
     */
    void grant(ServerPlayer player, Currency currency, long amount);

    /**
     * 原子发放信用点与青辉石。两种金额都必须为正；任一余额可能溢出时两币均不入账。
     * 该入口供系统补偿和受权限保护的管理命令使用，不是玩家间转账接口，也不计入日常 faucet 衰减。
     */
    default void grantBundle(ServerPlayer player, long creditAmount, long azureAmount) {
        throw new UnsupportedOperationException("This economy service does not support atomic bundle grants");
    }

    /**
     * 含每日限购计数器的事务扣费 (框架 spec 第三章): 当日经同一 dailyKey 累计扣费未超 dailyCap 且余额足才扣。
     *
     * @param dailyKey 每日限购计数键 (与职业经验软上限共用 UTC 翻日时钟, 经济文档 0.3-78)
     * @param dailyCap 当日该 key 的累计扣费上限
     * @return 扣成功返 true; 余额不足或超每日上限返 false (不扣)
     */
    boolean tryChargeDaily(ServerPlayer player, Currency currency, long amount, String dailyKey, long dailyCap);

    /**
     * 矿物收购 faucet 结算 (经济文档 1.1 最大 faucet + 8.1 ×10 锚价 + 第十一章衰减主闸): 把第 n 块高价矿按两层串联折成
     * 信用点入账。(1) 逐矿 steering 毛值 = {@link AbuseGuard#buyPrice} (per-ore 0.97 衰减至 1% 地板, 引导撞主闸前优先卖
     * 高价矿); (2) 毛值再经 {@link #grantDaily} 并入全服统一衰减主闸 (0.6 衰减 / 60000 档 / 1% 地板; 几何主项前 10 档 ≈ 14.9 万)。
     *
     * 契约变更 (第十一章决策 3): 此前直接 {@link #grant} 绕过主闸, 现并入主闸故返回值是"经主闸衰减后的净入账额"(随当日
     * 累计毛收入推进逐档递减, 深档可 &lt; 毛值), 不再等于逐矿毛单价。settleOreSale 与农夫卖菜共享同一每人每日
     * faucet 天花板 ({@link EconomyConstants#GLOBAL_DAILY_CREDIT_FAUCET_KEY} / {@link EconomyConstants#GLOBAL_DAILY_CREDIT_FAUCET_TIER})。
     *
     * @param player     卖矿玩家 (服务端)
     * @param ore        高价矿种 (决定逐矿软上限)
     * @param countSoFar 当日已产出该矿的累计数 n (含本块; 与 18.3 dailyOreCount 同口径)
     * @param basePrice  该矿基础收购价 (8.1 ×10 锚价: 钻石 500 / 金锭 120 / 残骸 4500)
     * @return 本块经衰减主闸后的净入账信用点 (&gt;= 0; 0 表示毛值不足 1 信用点或主闸深档夹地板后不足 1)
     */
    long settleOreSale(ServerPlayer player, HighValueOre ore, int countSoFar, double basePrice);

    /**
     * 把"连带破坏的高价矿产出物个数"回放进玩家当日矿物计数 (方案 B; Miner_Job_DesignSpec 第十章第一条反通胀第一道
     * 硬约束)。矿工连锁/隧道挖矿用 {@code destroyBlock(dropBlock=false)} 绕过了原版 {@code BlockEvent.BreakEvent},
     * 故连带块的产出不会经 {@link EconomySystem#onBlockBreak} 自动计数; 矿工子系统必须在物化连带产出时显式调用本法,
     * 否则满级矿工开连锁可整脉清矿而当日计数恒不增长 = 隐藏软上限/收购价递减对连锁产出完全失效的印钞口。
     *
     * 口径与单块挖矿统一 (方案 B "按产出物个数"): 内部经 {@link AbuseGuard#recordMinedOreDrops} 把 producedCount 累加进
     * 与 {@link EconomySystem#onBlockBreak} 同一 {@link PlayerAbuseState} 的当日计数, 共用同一隐藏软上限。AFK 冻结态 /
     * 非高价矿 / producedCount&lt;=0 不计 (内部判定)。
     *
     * @param player        挖矿玩家 (服务端权威)
     * @param block         被连带破坏的方块 (决定矿种; 非高价矿不计)
     * @param producedCount 本方块连带产出的物品总个数 (含连锁/时运额外掉落)
     * @return 计入后该矿种当日累计值; 非高价矿 / AFK 冻结 / producedCount&lt;=0 返回 -1
     */
    int recordMinedOreDrops(ServerPlayer player, Block block, int producedCount);

    /**
     * 含每日 faucet 衰减主闸的信用点入账 (经济文档 1.1/8.5 + 第十一章决策 2: 所有 faucet —— 矿工卖矿 / 农夫卖菜 /
     * 刷怪 —— 必须并入"每人每日信用点统一衰减主闸 (0.6 衰减 / 60000 档 / 1% 地板)", 复用 UTC 翻日; 否则各 faucet 各自
     * 私有上限即留印钞口。任务奖励是唯一有判据的例外, 见
     * {@link EconomyConstants#QUEST_DAILY_CREDIT_FAUCET_KEY})。主闸取代硬上限: 几何主项前 10 档 ≈ 14.9 万 (sum dailyCap*0.6^k, k=0..9 = 149093), 正常游玩落点
     * ~10 万 (正常) / ~14.9 万 (硬肝), 基本撞顶; 但 1% 地板使深档 (累计毛收入 >=60 万) 留极薄线性尾巴 (每 60000 毛 +600,
     * 不收敛、无数学硬顶), 该深档只有 xray/自动化挖得到, 实操封顶靠反矿透/反挂机巡查 (用户决策: 保留 1% 地板 + 巡查兜底)。
     *
     * 与扣费侧 {@link #tryChargeDaily} 对称 (发放侧每日计数): 当日经同一 faucetKey 累计入账每跨一个完整 dailyCap 档, 本批
     * 落在该档的毛收入按 {@link AbuseGuard#faucetCreditAfterDecay} 的逐档积分 (第 k 档系数 max(1%, 0.6^k)) 折算, 衰减后实发额
     * 经 {@link #grant} 落账本。矿工卖矿与农夫卖菜传同一 faucetKey 命名空间即共享同一每人每日信用点天花板。
     *
     * 与 {@link #tryChargeDaily} 的差异: 扣费侧超额"拒绝"(返 false 不扣); 发放侧超额"衰减"(仍发, 但实发额递减), 因 faucet
     * 软上限是"无形递减"不是"硬墙"(经济文档 8.5 / Miner_Job_DesignSpec 第六章无撞墙挫败)。
     *
     * @param player    入账玩家 (服务端权威)
     * @param rawCredit 本次拟入账的原始信用点 (必须 &gt; 0; 非法金额抛 {@link EconomyException.Reason#ILLEGAL_AMOUNT})
     * @param faucetKey faucet 计数键 (所有信用点 faucet 共用同一键即并入全服统一软上限)
     * @param dailyCap  每日信用点软上限 (累计入账超出后逐档衰减; 必须 &gt; 0)
     * @return 本次衰减后实际入账的信用点 (&gt;= 0; 0 表示衰减后不足 1 信用点)
     */
    long grantDaily(ServerPlayer player, long rawCredit, String faucetKey, long dailyCap);

    /**
     * 含每人每日产出硬上限的青辉石入账 (经济文档 8.5: 所有战斗 faucet —— 含精英怪贡献池 —— 必须并入每人每日上限,
     * 否则刷精英 = 绕过上限的印钞口; economy-02 修复)。当前唯一青辉石龙头是精英怪击杀
     * ({@link com.miningdim.champion.integration.ChampionRewardHandler})。
     *
     * 与信用点侧 {@link #grantDaily} 的差异: 信用点是"逐档衰减"(超额仍发但实发递减), 青辉石是"硬截断"(当日累计达 cap 后
     * 本批不发, 未达则只发到刚好填满 cap)。青辉石量纲小且无 per-unit steering 需求, 硬截断更直观且无需小数 carry。
     * 复用与信用点 faucet 同一 (playerId, faucetKey) 每日累计计数器 + UTC 翻日时钟 (单一翻日口径)。
     *
     * @param player   入账玩家 (服务端权威)
     * @param amount   本次拟入账的青辉石原始量 (必须 &gt; 0; 非法金额抛 {@link EconomyException.Reason#ILLEGAL_AMOUNT})
     * @param dailyCap 每人每日青辉石产出硬上限 (必须 &gt; 0; 当日累计达此值后本批被截断)
     * @return 本次实际入账的青辉石 (0 表示当日已撞上限; &gt;0 且 &lt; amount 表示被截断到上限)
     */
    long grantAzureDaily(ServerPlayer player, long amount, long dailyCap);

    /**
     * 玩家当前是否处于 AFK 经济冻结态 (经济文档 18.4 反挂机; Miner_Job_DesignSpec 第九章反挂机红线)。
     * 供矿工子系统在发放挖矿经验 / 产矿计数前前置拦截挂机玩家 (AFK 期间不计经验、不计产矿)。
     *
     * 冻结态由经济子系统 {@link AbuseGuard#evaluateAfk} 在降频 tick 评估写入 {@link PlayerAbuseState#afkFrozen()};
     * 本法只读该字段, 不触发评估 (评估时机由经济子系统的 tick 主导)。
     *
     * @param player 玩家 (服务端权威)
     * @return true=处于 AFK 冻结态
     */
    boolean isAfkFrozen(ServerPlayer player);

    /**
     * 只读地取该玩家当日各 faucet 计数器的累计值 (WebUI 首屏 player.profile 的"今日入账"两栏)。返回数组与
     * faucetKeys 同序等长, 翻日口径与 {@link #grantDaily}/{@link #grantAzureDaily} 完全一致。
     *
     * 口径按 key 而定, 调用方必须知道自己查的是哪一个 —— 这是账本本身的记法, 不是本方法能统一的:
     *  - {@link EconomyConstants#GLOBAL_DAILY_CREDIT_FAUCET_KEY}: 记的是 {@link #grantDaily} 的 rawCredit,
     *    即衰减主闸打折<b>之前</b>的毛额, 不是玩家到手额 (方法名的 Gross 指这个);
     *  - {@link EconomyConstants#AZURE_DAILY_FAUCET_KEY}: 青辉石走硬截断, 记的是实际入账量, 天然是到手额。
     *    两栏口径刻意不对称, 展示层必须逐栏写明, 不许笼统合成一句"今日入账"。
     *
     * default 抛而不是返 0 或空数组: 无持久层的 GameTest 替身实现没有 faucet 计数器可言, 给它们一个"恒 0"
     * 的默认值等于让假数据静默通过断言。没有账本就该在调用点炸出来。
     *
     * @param faucetKeys 至少一个非空 faucet 计数键
     * @return 与 faucetKeys 同序的当日累计值; 当日无记录返 0
     */
    default long[] todayFaucetGross(ServerPlayer player, List<String> faucetKeys) {
        throw new UnsupportedOperationException("This economy service does not track daily faucet counters");
    }

    /**
     * 当前 UTC 日戳 (epochDay), 与 {@link #grantDaily}/{@link #todayFaucetGross} 的翻日判据同一来源。
     *
     * 暴露它是为了让账本之外的每日计数器 (职业的 per-job dailyXp) 能与 faucet 计数器用<b>同一个</b>日戳判翻日。
     * 各调用方自行算日戳会在跨午夜的那一次请求里产生两套口径 —— 同一份 player.profile 回执可能一栏按今天、
     * 另一栏按昨天，那种偏差极难复现也极难归因。
     *
     * default 抛的理由同 {@link #todayFaucetGross}: 没有 abuseGuard 的替身实现给不出可信日戳, 返 0 会让
     * "所有进度恒按跨日处理"这种假数据静默通过断言。
     */
    default long currentDayStamp() {
        throw new UnsupportedOperationException("This economy service does not track a day stamp");
    }

    /**
     * 玩家当前是否处于矿区死亡再入冷却或死亡实例再入锁内 (18.6 death.reentryCooldownTicks / lockInstanceTicks)。
     *
     * @param player           请求进入矿区的玩家 (服务端权威)
     * @param targetInstanceId 拟进入的实例 id (-1 表示尚未分配具体实例, 仅查全局死亡再入冷却)
     * @param nowTick          当前服务端 gameTime (与 {@link EconomySystem#onDeath} 口径一致)
     * @return true=仍处于冷却或实例锁内, 应拒绝入场
     */
    default boolean isDeathReentryBlocked(ServerPlayer player, long targetInstanceId, long nowTick) {
        return false;
    }
}
