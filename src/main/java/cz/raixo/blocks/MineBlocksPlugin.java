package cz.raixo.blocks;

import co.aikar.commands.BukkitCommandManager;
import co.aikar.commands.MessageType;
import com.tcoded.folialib.FoliaLib;
import cz.raixo.blocks.acf.ColorsFormatter;
import cz.raixo.blocks.block.MineBlock;
import cz.raixo.blocks.block.rewards.offline.OfflineRewardsStorage;
import cz.raixo.blocks.commands.MBCommand;
import cz.raixo.blocks.config.MineBlocksConfig;
import cz.raixo.blocks.gui.Gui;
import cz.raixo.blocks.integration.IntegrationManager;
import cz.raixo.blocks.listener.BlocksListener;
import cz.raixo.blocks.managers.RespawnTaskManager;
import cz.raixo.blocks.menu.listener.EditListener;
import lombok.Getter;
import lombok.SneakyThrows;
import net.kyori.adventure.platform.bukkit.BukkitAudiences;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Collectors;

@Getter
public class MineBlocksPlugin extends JavaPlugin {

    private FileConfiguration config;
    private MineBlocksConfig configuration;
    private IntegrationManager integrationManager;
    private final BlockRegistry blockRegistry = new BlockRegistry();
    private BukkitCommandManager commandManager;
    private EditListener editValuesListener;
    private BukkitAudiences bukkitAudiences;
    private File storageFolder;
    private OfflineRewardsStorage offlineRewards;
    private RespawnTaskManager respawnTaskManager;
    private FoliaLib foliaLib;
    /** Single writer for config.yml and block data files: keeps write order, keeps I/O off the main thread. */
    private final java.util.concurrent.ExecutorService fileWriter = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "MineBlocks-FileWriter");
        thread.setDaemon(true);
        return thread;
    });
    private com.tcoded.folialib.wrapper.task.WrappedTask autosaveTask;
    /** Block progress autosave period (5 minutes). */
    private static final long AUTOSAVE_PERIOD_TICKS = 20L * 60L * 5L;

    @Override
    public void onEnable() {
        foliaLib = new FoliaLib(this);

        storageFolder = new File(getDataFolder(), "storage");
        createFolders();
        offlineRewards = new OfflineRewardsStorage(storageFolder);
        bukkitAudiences = BukkitAudiences.create(this);
        Gui.enable(this);
        saveDefaultConfig();
        commandManager = new BukkitCommandManager(this);
        commandManager.usePerIssuerLocale(false);
        for (MessageType messageType : List.of(MessageType.HELP, MessageType.ERROR, MessageType.SYNTAX, MessageType.INFO)) {
            commandManager.setFormat(messageType, new ColorsFormatter());
        }
        commandManager.registerCommand(new MBCommand(this));
        foliaLib.getScheduler().runLater(wrappedTask -> {
            editValuesListener = new EditListener(this);
            getServer().getPluginManager().registerEvents(editValuesListener, this);
            getServer().getPluginManager().registerEvents(new BlocksListener(this), this);
            load();
        }, 1L);
        respawnTaskManager = new RespawnTaskManager(this);
        // Block progress (HP, player breaks) used to be saved only in onDisable: a crash lost everything.
        autosaveTask = foliaLib.getScheduler().runTimer(this::autosaveBlocks, AUTOSAVE_PERIOD_TICKS, AUTOSAVE_PERIOD_TICKS);
    }

    private void load() {
        configuration = new MineBlocksConfig(this, getConfig());
        try {
            integrationManager = new IntegrationManager(this);
        } catch (IllegalStateException e) {
            getLogger().warning(e.getMessage());
            getLogger().warning("Please note that plugin will not work unless you install required dependencies!");
            commandManager.unregisterCommands();
            return;
        }
        for (MineBlock block : configuration.getBlocksConfig().getBlocks(this)) {
            blockRegistry.register(block);
        }
        logInfo("Loaded blocks from the config: {0}",
                blockRegistry.getBlocks().stream()
                        .map(MineBlock::getId)
                        .collect(Collectors.joining(", "))
        );
        logInfo("MineBlocks enabled successfully!");
    }

    @Override
    public void onDisable() {
        if (autosaveTask != null) {
            foliaLib.getScheduler().cancelTask(autosaveTask);
        }
        // Drain pending async writes first so an older autosave snapshot cannot land after the final save.
        fileWriter.shutdown();
        try {
            if (!fileWriter.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) {
                getLogger().warning("Pending file writes did not finish within 10 s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        unload();
    }

    /**
     * Snapshots each block on the thread that owns its location and writes it asynchronously and atomically.
     */
    private void autosaveBlocks() {
        for (MineBlock block : new ArrayList<>(blockRegistry.getBlocks())) {
            block.runAtLocation(() -> {
                try {
                    byte[] data = block.snapshotData();
                    File file = MineBlock.getStoragePath(this, block);
                    submitWrite(() -> {
                        // The block may have been deleted meanwhile: do not resurrect its data file.
                        if (blockRegistry.get(block.getId()) != block) return;
                        try {
                            MineBlock.writeDataAtomically(file, data);
                        } catch (IOException e) {
                            getLogger().log(Level.SEVERE, "Failed to autosave block " + block.getId(), e);
                        }
                    });
                } catch (IOException e) {
                    getLogger().log(Level.SEVERE, "Failed to snapshot block " + block.getId(), e);
                }
            });
        }
    }

    private void submitWrite(Runnable write) {
        if (isEnabled() && !fileWriter.isShutdown()) {
            fileWriter.execute(write);
        } else {
            write.run();
        }
    }

    private void unload() {
        if (integrationManager != null)
            integrationManager.disable();
        if (!storageFolder.exists())
            createFolders();
        closeAllGuis();
        blockRegistry.unregisterAll(block -> {
            try {
                block.saveData(MineBlock.getStoragePath(this, block));
            } catch (IOException e) {
                getLogger().log(Level.SEVERE, "Failed to save block " + block.getId(), e);
            }
        });
        logInfo("MineBlocks disabled successfully!");
    }

    public void reload() {
        closeAllGuis();
        unload();
        reloadConfig();
        load();
    }

    public void logInfo(String msg, Object... args) {
        getLogger().log(Level.INFO, msg, args);
    }

    public void logWarn(String msg, Object... args) {
        getLogger().log(Level.WARNING, msg, args);
    }

    @Override
    public File getFile() {
        return super.getFile();
    }

    /**
     * Serializes the configuration on the calling thread (the thread that just changed it, so the snapshot is
     * consistent) and writes it asynchronously and atomically. Never mutate {@link #getConfig()} off the main thread.
     */
    public void saveConfiguration() {
        if (config == null) return;
        final String data = config.saveToString();
        final File file = getConfigFile();
        submitWrite(() -> writeConfigAtomically(file, data));
    }

    private void writeConfigAtomically(File file, String data) {
        try {
            java.nio.file.Path target = file.toPath();
            java.nio.file.Path tmp = target.resolveSibling(file.getName() + ".tmp");
            java.nio.file.Files.writeString(tmp, data, java.nio.charset.StandardCharsets.UTF_8);
            try {
                java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Failed to save config.yml", e);
        }
    }

    public void closeAllGuis() {
        for (Gui<?> gui : new ArrayList<>(Gui.getOpenGuis())) {
            for (Player viewer : new ArrayList<>(gui.getViewers())) {
                viewer.closeInventory();
            }
        }
    }

    @NotNull
    @Override
    public FileConfiguration getConfig() {
        if (config == null) reloadConfig();
        return config;
    }

    @Override
    public void reloadConfig() {
        File file = getConfigFile();
        if (!file.exists()) {
            createFolders();
            saveDefaultConfig();
        }
        config = YamlConfiguration.loadConfiguration(file);
    }

    @Override
    public void saveConfig() {
        if (config != null) writeConfigAtomically(getConfigFile(), config.saveToString());
    }

    private File getConfigFile() {
        return new File(getDataFolder(), "config.yml");
    }

    private void createFolders() {
        getDataFolder().mkdirs();
        storageFolder.mkdirs();
    }

}
