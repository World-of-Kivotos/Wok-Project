package com.miningdim.power.grid;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 多方块机器的无方块实体从属格实现此接口，将线缆连接与电网 FE 能力查询单跳重定向到主格坐标。
 * 置于 {@code wok-power} 模块内，避免电力模块反向依赖下游职业模块。
 */
public interface EnergyProxyBlock {

    /**
     * 返回当前方块格对应的 FE 能力宿主坐标。主格返回自身 {@code pos}，从属格返回主格坐标。
     */
    BlockPos energyHostPos(BlockState state, BlockPos pos);
}
