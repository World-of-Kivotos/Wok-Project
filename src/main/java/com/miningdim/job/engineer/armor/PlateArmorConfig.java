package com.miningdim.job.engineer.armor;

import net.minecraftforge.common.ForgeConfigSpec;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** 插板护甲的服务端平衡配置。四张矩阵均按 I轻、I中、I重、II轻……VI重排列。 */
public final class PlateArmorConfig {

    private static final List<Double> DEFAULT_R = List.of(
            0.45D, 0.50D, 0.55D,
            0.60D, 0.65D, 0.70D,
            0.75D, 0.80D, 0.85D,
            0.85D, 0.88D, 0.90D,
            0.90D, 0.92D, 0.94D,
            0.94D, 0.96D, 0.98D);

    /* I 级只靠 R 区分构型；II-VI 逐步获得穿甲段缓冲，且始终显著低于同格 R。 */
    private static final List<Double> DEFAULT_Q = List.of(
            0.00D, 0.00D, 0.00D,
            0.02D, 0.05D, 0.08D,
            0.08D, 0.10D, 0.15D,
            0.15D, 0.20D, 0.25D,
            0.25D, 0.35D, 0.45D,
            0.45D, 0.50D, 0.55D);

    private static final List<Double> DEFAULT_G = List.of(
            0.35D, 0.40D, 0.45D,
            0.45D, 0.50D, 0.55D,
            0.60D, 0.68D, 0.70D,
            0.70D, 0.76D, 0.78D,
            0.78D, 0.84D, 0.86D,
            0.86D, 0.88D, 0.90D);

    private static final List<Double> DEFAULT_T = List.of(
            16.0D, 20.0D, 24.0D,
            24.0D, 32.0D, 38.0D,
            38.0D, 48.0D, 58.0D,
            58.0D, 72.0D, 84.0D,
            84.0D, 96.0D, 112.0D,
            112.0D, 128.0D, 154.0D);

    private final ForgeConfigSpec.ConfigValue<List<? extends Double>> ballisticProtection;
    private final ForgeConfigSpec.ConfigValue<List<? extends Double>> armorPiercingBuffer;
    private final ForgeConfigSpec.ConfigValue<List<? extends Double>> generalProtection;
    private final ForgeConfigSpec.ConfigValue<List<? extends Double>> pressureCapacity;
    private final ForgeConfigSpec.IntValue energyCapacity;
    private final ForgeConfigSpec.IntValue fePerAbsorbedDamage;
    private final ForgeConfigSpec.DoubleValue lightMovement;
    private final ForgeConfigSpec.DoubleValue mediumMovement;
    private final ForgeConfigSpec.DoubleValue heavyMovement;
    private final Map<PlateArmorConstructionMaterial, MaterialProfile> materialProfiles =
            new EnumMap<>(PlateArmorConstructionMaterial.class);

    /** 四张矩阵的固定元素个数 (6 档位 x 3 构型 = 18)。 */
    private static final int MATRIX_SIZE = PlateArmorTier.values().length * PlateArmorWeight.values().length;

    private PlateArmorConfig(ForgeConfigSpec.Builder builder) {
        builder.push("plateArmor");
        builder.comment("All 18-value matrices use order I-light, I-medium, I-heavy, then II-light ... VI-heavy.");
        // 使用整表 define 而非 defineList: Forge 的 defineList 纠错会删除越界元素导致矩阵缩水为 17 项,
        // 整表校验失败时直接回落 18 元默认表并由 Forge 自动打 WARN (hot-reload-config-datapack-02)。
        ballisticProtection = builder.comment("R: protection applied to tacz:bullet and tacz:bullet_void normal ballistic segments.")
                .<List<? extends Double>>define("ballisticProtectionR", DEFAULT_R,
                        value -> isFixedList(value, MATRIX_SIZE, PlateArmorConfig::isRate));
        armorPiercingBuffer = builder.comment("Q: buffer applied only to tacz:bullet_ignore_armor and tacz:bullet_void_ignore_armor.")
                .<List<? extends Double>>define("armorPiercingBufferQ", DEFAULT_Q,
                        value -> isFixedList(value, MATRIX_SIZE, PlateArmorConfig::isRate));
        generalProtection = builder.comment("G: protection of the covered portion of eligible non-TaCZ combat damage.")
                .<List<? extends Double>>define("generalProtectionG", DEFAULT_G,
                        value -> isFixedList(value, MATRIX_SIZE, PlateArmorConfig::isRate));
        pressureCapacity = builder.comment("T: per-hit covered damage capacity for eligible non-TaCZ combat damage.")
                .<List<? extends Double>>define("pressureCapacityT", DEFAULT_T,
                        value -> isFixedList(value, MATRIX_SIZE, PlateArmorConfig::isNonNegative));

        builder.push("power");
        energyCapacity = builder.comment(
                        "FE buffer carried by a plate armor. Stored on the item stack, so it travels with the",
                        "armor through chests and trades.")
                .defineInRange("energyCapacity", 2_000_000, 0, 2_000_000_000);
        fePerAbsorbedDamage = builder.comment(
                        "FE drained per point of damage the plate actually absorbs. Charged on absorption only:",
                        "an idle plate never drains, and the cost scales with how much punishment it soaked.",
                        "Set to 0 to disable the power requirement entirely.")
                .defineInRange("fePerAbsorbedDamage", 5_000, 0, 10_000_000);
        builder.pop();

        builder.push("movement");
        lightMovement = builder.comment("Light plate movement modifier; 0.10 = +10%, MULTIPLY_TOTAL.")
                .defineInRange("light", 0.10D, -0.95D, 10.0D);
        mediumMovement = builder.comment("Medium plate movement modifier.")
                .defineInRange("medium", 0.0D, -0.95D, 10.0D);
        heavyMovement = builder.comment("Heavy plate movement modifier; -0.12 = -12%, MULTIPLY_TOTAL.")
                .defineInRange("heavy", -0.12D, -0.95D, 10.0D);
        builder.pop();

        builder.push("materialProfiles");
        builder.comment("Version 2 material profiles. Legacy materialDurability values are intentionally not reused.",
                "Leak multipliers below 1 improve protection; values above 1 increase unblocked damage.");
        for (PlateArmorConstructionMaterial material : PlateArmorConstructionMaterial.values()) {
            builder.push(material.id());
            materialProfiles.put(material, new MaterialProfile(
                    builder.comment("Maximum durability for this construction material.")
                            .defineInRange("durability", material.defaultDurability(), 1, 100000),
                    builder.comment("Multiplier for the damage not blocked by R.")
                            .defineInRange("ballisticLeak", material.defaultBallisticLeakMultiplier(), 0.75D, 1.25D),
                    builder.comment("Multiplier for the damage not blocked by Q; a base Q of zero stays zero.")
                            .defineInRange("armorPiercingLeak", material.defaultArmorPiercingLeakMultiplier(),
                                    0.75D, 1.25D),
                    builder.comment("Multiplier for the damage not blocked by G.")
                            .defineInRange("generalLeak", material.defaultGeneralLeakMultiplier(), 0.75D, 1.25D),
                    builder.comment("Multiplier applied to T.")
                            .defineInRange("pressureCapacity", material.defaultPressureCapacityMultiplier(),
                                    0.75D, 1.25D),
                    builder.comment("Non-negative material movement penalty; 0.03 = -3%, MULTIPLY_TOTAL.")
                            .defineInRange("movementPenalty", material.defaultMovementPenalty(), 0.0D, 0.04D)));
            builder.pop();
        }
        builder.pop();
        builder.pop();
    }

    public static PlateArmorConfig define(ForgeConfigSpec.Builder builder) {
        return new PlateArmorConfig(builder);
    }

    public double ballisticProtection(PlateArmorTier tier, PlateArmorWeight weight) {
        return matrixValue("ballisticProtectionR", ballisticProtection, tier, weight);
    }

    public double armorPiercingBuffer(PlateArmorTier tier, PlateArmorWeight weight) {
        return matrixValue("armorPiercingBufferQ", armorPiercingBuffer, tier, weight);
    }

    public double generalProtection(PlateArmorTier tier, PlateArmorWeight weight) {
        return matrixValue("generalProtectionG", generalProtection, tier, weight);
    }

    public double pressureCapacity(PlateArmorTier tier, PlateArmorWeight weight) {
        return matrixValue("pressureCapacityT", pressureCapacity, tier, weight);
    }

    /** 单件护甲的随身电池容量。 */
    public static int energyCapacity() {
        return com.miningdim.job.engineer.EngineerConfig.PLATE_ARMOR.energyCapacity.get();
    }

    /** 每吸收一点伤害要扣的电。0 表示关闭电力需求。 */
    public static int fePerAbsorbedDamage() {
        return com.miningdim.job.engineer.EngineerConfig.PLATE_ARMOR.fePerAbsorbedDamage.get();
    }

    public double movementModifier(PlateArmorWeight weight) {
        return switch (weight) {
            case LIGHT -> lightMovement.get();
            case MEDIUM -> mediumMovement.get();
            case HEAVY -> heavyMovement.get();
        };
    }

    public int maxDurability(PlateArmorConstructionMaterial material) {
        return profile(material).durability().get();
    }

    public double ballisticLeakMultiplier(PlateArmorConstructionMaterial material) {
        return profile(material).ballisticLeak().get();
    }

    public double armorPiercingLeakMultiplier(PlateArmorConstructionMaterial material) {
        return profile(material).armorPiercingLeak().get();
    }

    public double generalLeakMultiplier(PlateArmorConstructionMaterial material) {
        return profile(material).generalLeak().get();
    }

    public double pressureCapacityMultiplier(PlateArmorConstructionMaterial material) {
        return profile(material).pressureCapacity().get();
    }

    public double movementPenalty(PlateArmorConstructionMaterial material) {
        return profile(material).movementPenalty().get();
    }

    private MaterialProfile profile(PlateArmorConstructionMaterial material) {
        MaterialProfile values = materialProfiles.get(material);
        if (values == null) {
            throw new IllegalArgumentException("unregistered plate armor material: " + material);
        }
        return values;
    }

    /**
     * 在配置加载/重载时一次性校验四个矩阵, 使非法配置在启动期就暴露。
     *
     * ForgeConfigSpec.defineList 的 Predicate 只校验单个元素, 长度写成 17 或 19 同样能通过。若不在此处
     * 拦下, 首个错误只会在玩家穿戴插板触发 PlayerTickEvent 时由 {@link #matrixValue} 抛出, 那是在服务端
     * tick 里崩, 而不是启动时给服主一条明确的配置错误。
     */
    public void validateMatrices() {
        matrixSize("ballisticProtectionR", ballisticProtection);
        matrixSize("armorPiercingBufferQ", armorPiercingBuffer);
        matrixSize("generalProtectionG", generalProtection);
        matrixSize("pressureCapacityT", pressureCapacity);
    }

    private static void matrixSize(String name,
                                   ForgeConfigSpec.ConfigValue<List<? extends Double>> configured) {
        int expected = PlateArmorTier.values().length * PlateArmorWeight.values().length;
        List<?> values = configured.get();
        if (values.size() != expected) {
            throw new IllegalStateException("plateArmor." + name + " must contain exactly " + expected
                    + " values, got " + values.size());
        }
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
                throw new IllegalStateException(
                        "plateArmor." + name + " contains a non-finite number at index " + i);
            }
        }
    }

    private static double matrixValue(String name,
                                      ForgeConfigSpec.ConfigValue<List<? extends Double>> configured,
                                      PlateArmorTier tier,
                                      PlateArmorWeight weight) {
        int index = tier.configIndex(weight);
        List<?> values = configured.get();
        if (values.size() != PlateArmorTier.values().length * PlateArmorWeight.values().length) {
            throw new IllegalStateException("plateArmor." + name + " must contain exactly 18 values, got "
                    + values.size());
        }
        Object value = values.get(index);
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new IllegalStateException("plateArmor." + name + " contains a non-finite number at index " + index);
        }
        return number.doubleValue();
    }

    private static boolean isFixedList(Object value, int expectedSize, Predicate<Object> elementValidator) {
        if (!(value instanceof List<?> list) || list.size() != expectedSize) {
            return false;
        }
        for (Object element : list) {
            if (!elementValidator.test(element)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isRate(Object value) {
        return value instanceof Number number
                && Double.isFinite(number.doubleValue())
                && number.doubleValue() >= 0.0D
                && number.doubleValue() < 1.0D;
    }

    private static boolean isNonNegative(Object value) {
        return value instanceof Number number
                && Double.isFinite(number.doubleValue())
                && number.doubleValue() >= 0.0D;
    }

    private record MaterialProfile(ForgeConfigSpec.IntValue durability,
                                   ForgeConfigSpec.DoubleValue ballisticLeak,
                                   ForgeConfigSpec.DoubleValue armorPiercingLeak,
                                   ForgeConfigSpec.DoubleValue generalLeak,
                                   ForgeConfigSpec.DoubleValue pressureCapacity,
                                   ForgeConfigSpec.DoubleValue movementPenalty) {
    }
}
