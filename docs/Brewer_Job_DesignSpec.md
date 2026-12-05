# 酿酒师职业 设计规范 (Brewer Job DesignSpec)

状态: 设计锁定, 第六节六期已全部实现并合入 main。代码真源为 `src/main/java/com/miningdim/job/brewer/`
(含 `cellar/` 与 `station/` 两个子包), 模块登记见 `docs/modules/module-registry.json` 的 `wok-job-brewer`;
不再以功能分支为准。

## 一、定位

至少七天周期的制造职业, 产出为酒。延续职业设计哲学 (FF14 生产职业思路): 主打经济产出与玩法深度,
战斗增益受控、严防战力叠叠乐。等级/经验走共享职业框架 capability (`JobId.BREWER`)。

完整生产闭环:
1. 酿酒台投料 -> 定时酿造 -> 产出"基酒"(年份 0), 品质按酿酒师等级 roll;
2. 基酒放入酒窖箱陈酿, 年份随时间长, 须不断填干小麦保鲜 (燃料门控);
3. 喝酒按强度 `S = 年份 × 品质系数` 获增益; 闪耀档触发各酒的"永久 (一条命)"特殊增益。

七天周期 = 酿造 (前半段, 分钟级) + 陈酿 (后半段, 天级长线), 主要时长在陈酿。

## 二、品质 (五档, 与其它职业一致)

品质决定"品质系数", 曲线由策划定:

| 档 | id | 系数 | 色 |
|---|---|---|---|
| 低级 | low | 1.0 | 灰 |
| 中级 | mid | 1.5 | 白 |
| 高级 | high | 2.0 | 青 |
| 超凡 | superb | 3.0 | 紫 |
| 闪耀 | brilliant | 5.0 | 金 |

品质在酿酒台酿造时按酿酒师等级加权 roll (高等级才可能出超凡/闪耀)。落地: `WineQuality`。

## 三、年份 (酒窖箱陈酿)

- 表示: 酒类型即物品身份 (九种酒各一 item), 品质 + 年份存 ItemStack NBT (`WineNbt`, 沿用厨师
  `ChefQualityNbt` 范式); 不为 45 个 (类型×品质) 各注册一个物品。
- 时钟: **现实挂钟** (服务端 `System.currentTimeMillis()`, 与经济衰减闸的 UTC 时间观同源)。理由:
  离线/区块卸载也陈酿 (酒窖本就该你不在也熟); "至少七天周期"字面=现实天; 一套经济时间观; 服务端权威,
  客户端动不了。默认 `MILLIS_PER_VINTAGE_YEAR = 86_400_000` (1 年份 = 现实一天)。
  - 潮汐 (Tide, Lightning-64/Tide 1.20.1, 不在本工程 classpath 不可硬依赖) 关联保留在**月相加成**:
    满月 (`level.getMoonPhase()==0`) 期间陈酿额外 +25% 年份增量, 呼应 Tide 满月夜出最稀有鱼的设计。纯
    原版 API 读取, 零耦合 —— 这才是与潮汐 mod 的真味连结, 与底层用挂钟还是 tick 无关。
- 取出: 中途从酒窖箱取出, 年份冻结暂停 (停在当前值, 放回继续累积), 不清零。
- 库存边界: 开箱及每次菜单操作前先结算旧库存；堆叠酒按实际瓶数耗粮，兼容已有存档中的同年份酒栈。
- 周期: 顶级酒满熟约 **3-4 周** (硬核长线; 软上限锚 ~25 年, 1 年/现实天)。

### 强度软上限 (防战力叠叠乐, 纯经济杠杆)

`S = 年份 × 品质系数` 不可无限放大 (几十年神酒会破坏"经济职业、战斗仅少量加成"哲学)。封顶用**部分软
上限 + 经济自限**, 不一刀切:

- **部分软上限**: 战斗类效果 (急迫/抗性/力量/移速/减伤) → 渐近低天花板 (递减, 越往上越难推, 保战斗
  平衡); 续航/经济类 (瞬恢/生命恢复/茅台经验) → 软上限更宽。年份本身不硬封, 继续涨只增**市场/陈酿价值**
  (老酒成跳蚤市场硬通货, 经济深度而非战力)。
- 具体软上限曲线数值落在喝酒效果阶段 (阶段 2 的 `BrewEffectEngine`)。

### 燃料门控 + 损坏 (升级版)

干小麦由小麦烘制 (要求量大, 长线职业的小麦 sink, 联动农夫经济):

- **耗量随年份递增**: 一瓶酒每陈酿 1 年份的耗量 = `BrewerConfig.DRIED_WHEAT_PER_BOTTLE_YEAR`
  (toml 键 `driedWheatPerBottleYear`, 默认 16, 即年份 0 时的基础量) + `BrewerConfig.FUEL_QUAD_COEF`
  (toml 键 `quadCoef`, 默认 5.0) × 年份² —— 加式二次递增, 不是线性乘式 (取证: `CellarSettle` 的
  `demandPerYear` 累加式与 `BrewerConfig`)。默认值下年份 10 的单瓶单年应耗 = 16 + 5×100 = 516, 是基础量的 32 倍。
  老酒烧钱凶 → 自然经济封顶 (推高年份的边际收益被干小麦成本吃掉, 这是软上限的经济一面)。
- **断粮 = 损坏**: 缺燃料结算时年份开始衰退 (倒扣); 短宽限期内补上可救; 衰退到 0 / 超宽限 → **变质**
  (打 spoiled 标记, buff 归零、不可再陈、卖不上价)。给"必须不断填充"真正的牙齿, 也封死燃料外免费陈酿。
- 递增公式 / 衰退速率 / 宽限期 / 变质态 的具体数值与懒结算逻辑落在酒窖箱阶段 (阶段 4); 懒结算为纯函数
  (输入 起始年份 / 流逝现实时间 / 可用燃料 -> 输出 终止年份 / 耗燃料 / 是否变质), 便于 GameTest。

> **燃料容量与旧档（2026-11-18 修复决策）**: 本轮确认保留 12 槽、每槽最多 16 瓶和满仓一天保障，
> 扩大容量，并接受“普通 64 件燃料槽 + 整数储备 + 存入/取出一组按钮”。储备可取回，不设只存不取限制。
> 默认配置、起始年份不超过 v10 时，持续满月一天最多增至 v11.25；连续结算耗粮的积分上界为
> `192 × [16 × (11.25 − 10) + 5/3 × (11.25³ − 10³)] = 139465`。加上不足 1 的旧燃料债后向
> 64 件整组取整，总容量为 139520（2180 组），涵盖在线分次结算和离线一次补结算。更高起始年份、
> 非默认配置或更长间隔不属于这项一天保障。交互槽仍最多 64 件，取出受槽内空位限制。
> 整数储备使用 `FuelReserve` NBT 与两段 16 位菜单同步。储备类型或数值非法时保留整个原始方块实体 NBT，并锁定打开、拆除和陈酿。管理员可备份后用 `/data get block X Y Z` 检查，再用 `/data modify block X Y Z FuelReserve set value N` 修复。N 是与干小麦槽合计不超过 139520 的非负整数。游戏内解锁后从首次结算重新计时。离线修复时可同时清零 `LastSettleEpochMillis` 以免补算锁定期间。若指令或结构强制替换锁定方块，服务器日志会给出原始 NBT 的 `/data get storage` 地址。旧档仅迁移实际可读
> 数量，已被旧 byte Count 截断的数量无法恢复。旧 JAR 不识别整数储备，不能直接降级读取新存档；
> 若需回退，应恢复升级前的完整存档备份。#94 自身负责酒窖拆除时返还酒、交换槽燃料和储备；#95 补上酿造台的拆除返还。
> 两层按顺序同批发布，实际合并须通过 dev 的维护者批准规则。

强度公式统一入口: `WineNbt.strength(stack) = 年份 × 品质系数` (软上限在效果映射层施加)。落地: `VintageClock`
(纯静态换算, 现实毫秒由调用方传入, 便于 GameTest 确定性验证) + `BrewerConstants` (单一来源可调常量)。

## 四、酒类型 (九种) 与喝酒效果

普通效果按强度 S 缩放 (S=0 的新酒几乎无效, 逼你陈酿); 闪耀档触发"永久 (一条命)"特殊增益:

| 类型 | 普通效果 | 闪耀 (永久·一条命) | 原料 |
|---|---|---|---|
| 白兰地 brandy | 急迫 (挖矿酒) | 永久急迫 | 小麦(大)·苹果 |
| 伏特加 vodka | 抗性提升 | 永久减伤 (烈酒钝感, 每层 5% 满 5 层 25%) | 小麦(超大) |
| 金酒 gin | 金心吸收 | 永久生命上限 (带帽) | 小麦·糖 |
| 朗姆酒 rum | 速度 | 永久移速 | 甘蔗·小麦 |
| 龙舌兰 tequila | 力量 | 永久力量 | 萝卜·小麦 |
| 茅台 maotai | 给经验值 | 职业经验加成 | 小麦·稻米 |
| 威士忌 whiskey | 瞬间恢复 | 周期性瞬间恢复 | 小麦 |
| 香槟 champagne | 生命恢复 | 常驻生命恢复 | 小麦 |
| 月光 moonshine | 赌博 (随机好/坏) | 永久随机良性词条 ×5 (满 5 层首次固化) | 烈酒·小麦 |

月光的"赌博"只存在于非闪耀的临时效果档: 按 `moonshineGoodProb(S)` (基础概率 + 每点强度增量, 带上限) 掷一次,
好结果从 `BrewEffectEngine.MOONSHINE_GOOD_POOL` (急迫/速度/力量/生命恢复/抗性提升) 抽一个并按软化强度给等级与时长,
坏结果从 `MOONSHINE_BAD_POOL` (中毒/反胃/虚弱/饥饿/缓慢) 抽一个, S 越高好结果概率越高。
闪耀档**不参与赌博**: 该酒类层数攒满 `BrewerConstants.MAX_LAYERS_PER_TYPE = 5` 后一次性固化 —— 用玩家 UUID
派生的确定性种子从 `MoonshinePerk` 的 8 条良性词条 (击退抗性 +0.2 / 护甲 +2 / 护甲韧性 +2 / 幸运 +1 / 移速 +4% /
攻击击退 +0.5 / 近战攻击 +1 / 永久夜视) 里不重复抽 5 条, 永久生效、死亡清零; 未满 5 层不固化任何东西, 也没有坏结果。
落地: `WineType` + `BrewEffectEngine` (临时好/坏效果池与掷取) + `MoonshinePerk` (闪耀永久良性词条池)。

## 五、闪耀永久增益 (一条命)

策划定: 可叠加, 但有上限, 死亡丢失。

> 实现已演进 (真源 `job/brewer/BrewBuffStore` + `BrewerConstants`, javadoc 标"设计锁定"): 永久增益改为 **per 酒类型 0..`MAX_LAYERS_PER_TYPE=5` 层** 模型 (每酒类独立计层, 喝闪耀酒按年份加层封顶 5, 层数决定增益强度), 取代下文 `MAX_PERMANENT_BUFFS=3` 全局 FIFO 描述; "死亡丢失 (一条命)" 语义经 `LivingDeathEvent` 清层保留。下文 FIFO 段为早期设计, 一律以层模型为准。

- 上限 `MAX_PERMANENT_BUFFS = 3`: 同时在身的永久增益封顶 3 个, 满则 FIFO 替换最旧。
- 死亡丢失: `LivingDeathEvent` 清空该玩家全部永久增益 + 摘除属性修饰/效果。
- 跨下线保留: 永久增益持久化 (`BrewBuffStore extends SavedData`), `PlayerLoggedInEvent` 重挂; 仅死亡清。
- 单项数值帽: 金酒永久生命上限有硬帽 `BrewerConfig.GLOBAL_BONUS_MAX_HEALTH_CAP_PCT` (toml 键
  `globalBonusMaxHealthCapPct`, 默认 1.0 = base 最大生命的 100%), 由 `GinMaxHealthManager.clampToGlobalCap`
  执行, 与塔罗共享同一跨职业帽; 伏特加永久减伤为 `BrewerConfig.VODKA_REDUCTION_PER_LAYER` (toml 键
  `vodkaReductionPerLayer`, 默认 0.05/层, 满 5 层 0.25) —— 设计原稿的 0.20 与之分叉, 见五之补。

落地: `BrewBuffStore` + `BrewPermanentBuffs` (后续阶段)。

## 五之补: 跨类型总帽缺口 (PENDING, 待主控拍板)

F028 全库审计复核确认: 九种闪耀永久层可同时叠满, 无职业门也无跨类型总帽, 构成战力叠叠乐。本节只陈述已核实
的事实与待决项, 不擅自拟定任何数值 —— 具体数值须主控拍板后另行落地。

**(1) 现状事实 (已核实)**:

- `BrewEffectEngine.applyOnDrink` 固化永久层时不读 `JobId.BREWER`; 酒是可自由交易的普通物品 (无绑定 NBT
  校验), 故非酿酒师玩家只要在跳蚤市场买齐九种闪耀高年份酒即可拿到全部九类永久层, 与酿酒师身份/等级无关。
- 九类各自独立封顶 `MAX_LAYERS_PER_TYPE=5`, 但彼此之间【无任何约束】——玩家可以同时把九类全部叠满。
- 已有的跨职业帽只覆盖两项: 最大生命 (`GinMaxHealthManager.clampToGlobalCap`, 与塔罗共享
  `GLOBAL_BONUS_MAX_HEALTH_CAP_PCT`) 与减伤 (`PlayerDamageReduction` 连乘 + `CombatConstants.PLAYER_MAX_REDUCTION`
  全局帽)。朗姆移速、龙舌兰近战攻击、白兰地永久急迫、威士忌/香槟周期回血、月光永久词条【全部无帽】。

**(2) 待主控拍板的五条**:

- 永久层是否加职业门 (仅 `JobId.BREWER` 且等级 >= N 才生效? 是否进一步收紧为"只喝自己酿的酒"——
  `WineNbt` 已存酿造者 UUID, 结构上具备条件, 但当前未启用此校验);
- 跨类型总帽的模型与数值 (同时生效的酒类数上限? 还是战斗向层与续航向层各设独立总预算? 预算取值多少);
- 朗姆移速 / 龙舌兰近战 / 威士忌与香槟周期回血 各自的单项数值帽;
- 周期回血 (威士忌/香槟) 是否改为脱战才生效, 若是则脱战判据取哪个 (与厨师/其它职业已有的脱战判定复用还是
  另立);
- 第五节「单项数值帽」一条遗留的设计原稿值 `0.20` 与代码现状 `VODKA_REDUCTION_PER_LAYER 0.05×5=0.25`
  的分叉, 以哪个为准。

**(3) 本轮已做的过渡措施**:

- 九类每层收益的数值 (`GIN_MAX_HEALTH_PCT_PER_LAYER` / `VODKA_REDUCTION_PER_LAYER` /
  `RUM_MOVE_SPEED_PCT_PER_LAYER` / `TEQUILA_ATTACK_PER_LAYER` / `WHISKEY_HEAL_PCT_PER_LAYER` /
  `CHAMPAGNE_HEAL_PCT_PER_LAYER` / `MAOTAI_XP_PCT_PER_LAYER` 等) 已全部搬进 `miningdim-brewer.toml`
  (`BrewerConfig`, F086), 拍板后改 toml 数值即可收紧, 无需重编译。
- 一旦拍板跨类型总帽, 减伤类新增/调整必须继续走 `combat/PlayerDamageReduction` 那套单点乘法非线性结算
  + 全局帽的既有范式 (与凝脂/矿脉抗性/烈酒钝感/女祭司预知同一套), 严禁另起炉灶。

## 六、实现分期 (原子提交)

1. 地基 (本提交): `WineQuality` / `WineType` / `BrewerConstants` / `VintageClock` / `WineNbt` /
   `BrewerSystem` 占位登记 + `JobId.BREWER` 接入 + 地基 GameTest。编译 + GameTest 全绿。
2. 酒物品 + 喝酒普通效果 + lang。
3. 酿酒台 (方块/BE/menu/screen + 按等级 roll 品质 + 酿造经验) + 酿造配方 + 干小麦配方。
4. 酒窖箱 (方块/BE/menu/screen + 年份陈酿 + 燃料门控 + 满月加成 + 取出冻结)。
5. 闪耀永久增益 (Store/封顶/死亡清/登录重挂) + 九种闪耀特殊。
6. 月光赌博表 + 收尾打磨。

每期: 编译 (JDK17) + `runGameTestServer` 全绿 (验 `run/logs/latest.log` 的 `All N required tests passed`)
后再提交。

## 七、与腐烂底座的接线 (消费点, 提交 `39567343`)

酿酒台是腐烂底座的**消费点**之一 (见 [`Spoilage_Granary_DesignSpec.md`](Spoilage_Granary_DesignSpec.md)
「消费点改造 · 酿酒台」): **统计投料时跳过已腐烂的, 扣料先扣最老的**。

- `BrewRecipes.match(input, nowMinute)` 与 `consume(input, type, nowMinute)`: 聚合投料计数时跳过已腐烂的槽
  —— 拿烂料凑数凑不出配方 (配方是精确匹配), 于是烂料在酿酒台**开不了工**, 不用额外拦;
  扣料按**剩余分钟从少到多**扣 (同一味料横跨几格时), 已腐烂的槽与统计同口径地不参与。
- `BrewingStationBlockEntity` 开酿 / 推进 / 完成三帧与扣料都读同一个 `nowMinute()`
  (私有方法, 取 `FreshnessClockData`; 客户端渲染不碰配方)。
- 腐烂判定走 `FreshnessCheck.isRottenNow`, 不腐烂的东西永远不算烂。
- **酒不盖章:** 九种酒都不在易腐类别标签里 (`freshness/*`), 参与腐烂的只有投料;
  这与「酿酒师的产出不随放久变坏」一致 —— 陈酿本来就是这个职业的时间玩法。
- 依赖: 本模块登记表与 `module-registry.json` 各多一条 `wok-freshness`。
- 测试: `BrewingStationGameTests` 多 2 条 (烂料不计入; 先扣最老且不碰烂的),
  全量 2255 条 required tests 全绿。
