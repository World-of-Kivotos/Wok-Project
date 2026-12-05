package com.miningdim.power.cable;

import com.miningdim.power.PowerRegistry;
import com.miningdim.power.grid.EnergyNetworkManager;
import com.miningdim.power.grid.EnergyNetworkSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.energy.IEnergyStorage;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;

/**
 * 线缆方块实体。刻意无 ticker: 全部搬电工作由 {@link EnergyNetworkManager} 每 settlement 统一做 (抗掉刻),
 * 本 BE 只负责三件事: onLoad 并网 / setRemoved 拆网 / 对外暴露一个 receive-only 的 FE 能力挂在本网瞬态缓冲上。
 *
 * receive-only (canReceive=true, canExtract=false): 推式发电机可把电推进线缆 -> 汇入本网缓冲;
 * 消费端一律由 manager 主动 push, 不经此 cap 反向抽, 从而杜绝 "端点自拉 + manager push" 双计。
 */
public final class EnergyCableBlockEntity extends BlockEntity {

    private final IEnergyStorage energyView = new IEnergyStorage() {
        @Override
        public int receiveEnergy(int maxReceive, boolean simulate) {
            EnergyNetworkManager manager = manager();
            if (manager == null) {
                return 0;
            }
            int capped = Math.min(maxReceive, material().transientBufferCap());
            return manager.receiveIntoNetwork(worldPosition, capped, simulate);
        }

        @Override
        public int extractEnergy(int maxExtract, boolean simulate) {
            return 0;
        }

        @Override
        public int getEnergyStored() {
            EnergyNetworkManager manager = manager();
            if (manager == null) {
                return 0;
            }
            // 合网后本网存量可短暂高于木桶容量; 对外读数按 Forge IEnergyStorage 的事实约定夹在容量内, 否则
            // 第三方 mod 用 max-stored 算余量会拿到负数。内部结算照旧用真实存量, 不受这层展示夹紧影响。
            return Math.min(manager.storedAt(worldPosition), manager.capacityAt(worldPosition));
        }

        @Override
        public int getMaxEnergyStored() {
            EnergyNetworkManager manager = manager();
            return manager == null ? 0 : manager.capacityAt(worldPosition);
        }

        @Override
        public boolean canExtract() {
            return false;
        }

        @Override
        public boolean canReceive() {
            return true;
        }
    };

    private final LazyOptional<IEnergyStorage> energyCap = LazyOptional.of(() -> energyView);
    /** 仅在 Forge 区块卸载回调 onChunkUnloaded 置真，供 setRemoved 区分卸载与玩家拆除 (power-12 / ops-perf-08)。 */
    private boolean chunkUnloading;

    public EnergyCableBlockEntity(BlockPos pos, BlockState state) {
        super(PowerRegistry.ENERGY_CABLE_BE.get(), pos, state);
    }

    private CableProfile material() {
        if (getBlockState().getBlock() instanceof EnergyCableBlock cable) {
            return cable.material();
        }
        throw new IllegalStateException("energy cable block entity at non-cable state " + worldPosition);
    }

    @Nullable
    private EnergyNetworkManager manager() {
        return level instanceof ServerLevel serverLevel ? EnergyNetworkManager.get(serverLevel) : null;
    }

    /** 本网网温 (°C), 供 Jade 服务端数据提供者读 (温度是服务端权威, 不可客户端直读)。 */
    public double networkTemperatureC() {
        EnergyNetworkManager manager = manager();
        return manager == null ? com.miningdim.power.grid.CableThermics.AMBIENT_C
                : manager.networkTemperatureAt(worldPosition);
    }

    /** 本网上一 settlement 负载率 (送达/额定), 供 Jade 显示。 */
    public double networkLoadRatio() {
        EnergyNetworkManager manager = manager();
        return manager == null ? 0.0 : manager.networkLoadRatioAt(worldPosition);
    }

    /** 后续 Jade 集成只读取不可变快照；空值仅表示客户端侧或服务端尚未完成并网。 */
    public Optional<EnergyNetworkSnapshot> networkSnapshot() {
        EnergyNetworkManager manager = manager();
        return manager == null ? Optional.empty() : manager.snapshotAt(worldPosition);
    }

    @Override
    public void onLoad() {
        super.onLoad();
        if (level instanceof ServerLevel serverLevel) {
            // Forge queues onLoad until the next tick. The cable may already have been removed or replaced.
            if (isRemoved() || serverLevel.getBlockEntity(worldPosition) != this) {
                return;
            }
            EnergyNetworkManager.get(serverLevel).addCable(worldPosition, material());
            EnergyCableBlock.refreshConnectionState(serverLevel, worldPosition);
            for (Direction direction : Direction.values()) {
                BlockPos neighborPos = worldPosition.relative(direction);
                if (serverLevel.hasChunkAt(neighborPos)
                        && serverLevel.getBlockEntity(neighborPos) instanceof EnergyCableBlockEntity) {
                    EnergyCableBlock.refreshConnectionState(serverLevel, neighborPos);
                }
            }
        }
    }

    @Override
    public void onChunkUnloaded() {
        super.onChunkUnloaded();
        chunkUnloading = true;
    }

    @Override
    public void setRemoved() {
        EnergyNetworkManager manager = manager();
        if (manager != null) {
            if (chunkUnloading) {
                manager.markUnloaded(worldPosition);
            } else {
                manager.removeCable(worldPosition);
            }
        }
        energyCap.invalidate();
        super.setRemoved();
    }

    @Override
    public <T> LazyOptional<T> getCapability(Capability<T> cap, @Nullable Direction side) {
        if (cap == ForgeCapabilities.ENERGY) {
            return energyCap.cast();
        }
        return super.getCapability(cap, side);
    }
}
