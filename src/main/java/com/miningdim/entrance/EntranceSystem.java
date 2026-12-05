package com.miningdim.entrance;

import com.miningdim.core.Subsystem;
import com.miningdim.registry.ModBlockEntities;
import com.miningdim.registry.ModCreativeTabs;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * 入口方块子系统入口 (R4)。装配本子系统自己的 DeferredRegister:
 *  - {@link ModBlockEntities}: 入口方块实体类型 (浮空字 + 触发冷却);
 *  - {@link ModCreativeTabs}:  mod 创造物品栏 (入口方块入栏)。
 *
 * 入口方块 ({@code entrance_*}) 本身与其 BlockItem 由基础 registry holder (ModBlocks/ModItems) 在主类
 * 构造期统一注册 (与 mining_portal/fake_ore 同批), 本子系统只补方块实体类型与创造栏这两个 entrance 专属注册表。
 *
 * 不直接 import entry 实现: 入口方块 -> 入场流程经 {@link EntranceHooks} seam, 由 entry 子系统在服务端
 * 启动期反向 bind (见 EntrySystem.onServerStarted)。故本子系统对 entry 零编译依赖, 注入顺序无前置要求。
 */
public final class EntranceSystem implements Subsystem {

    private static final String SERVER_CONFIG_FILE = "miningdim-server.toml";

    @Override
    public void register(IEventBus modBus, IEventBus forgeBus) {
        ModBlockEntities.register(modBus);
        ModCreativeTabs.register(modBus);
        // hot-reload-config-datapack-11: SERVER 配置热重载后切主线程刷新所有已加载入口的 TextDisplay 标签。
        modBus.addListener(this::onConfigReloading);
        forgeBus.addListener((LevelEvent.Unload event) -> EntranceBlockEntity.onLevelUnload(event.getLevel()));
        forgeBus.addListener((ServerStoppingEvent event) -> EntranceBlockEntity.clearLoaded());
    }

    private void onConfigReloading(ModConfigEvent.Reloading event) {
        ModConfig cfg = event.getConfig();
        if (cfg.getType() != ModConfig.Type.SERVER || !SERVER_CONFIG_FILE.equals(cfg.getFileName())) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            server.execute(EntranceBlockEntity::refreshAllLoaded);
        }
    }

    @Override
    public String name() {
        return "EntranceSystem";
    }
}
