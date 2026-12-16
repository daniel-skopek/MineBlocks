package cz.raixo.blocks.listener;

import cz.raixo.blocks.MineBlocksPlugin;
import cz.raixo.blocks.block.MineBlock;
import cz.raixo.blocks.block.tool.RequiredTool;
import cz.raixo.blocks.config.options.NotificationType;
import cz.raixo.blocks.util.color.Colors;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class BlocksListener implements Listener {

    // Sent twice: early for low-ping players, later for laggy Bedrock clients
    private static final long[] RESYNC_DELAYS_TICKS = {2L, 10L};

    private final MineBlocksPlugin plugin;
    private final Map<UUID, Long> lastBreak = new java.util.concurrent.ConcurrentHashMap<>();

    public BlocksListener(MineBlocksPlugin plugin) {
        this.plugin = plugin;
    }

    private boolean isAfk(Player player) {
        if (!plugin.getConfiguration().getOptionsConfig().isAfkEnabled()) return false;
        return plugin.getIntegrationManager().getAfkProvider().isAFK(player);
    }

    private NotificationType getNotificationType() {
        return plugin.getConfiguration().getOptionsConfig().getNotificationType();
    }

    private int getGlobalBreakLimit() {
        return plugin.getConfiguration().getOptionsConfig().getBlockBreakLimit();
    }

    private boolean hasValidTool(MineBlock block, Player player) {
        RequiredTool requiredTool = block.getRequiredTool();
        if (requiredTool == null) return true;
        return requiredTool.test(player.getInventory().getItemInMainHand());
    }

    /**
     * Bedrock clients (Geyser) predict block breaking on their side. When the break is cancelled,
     * the server's block update can arrive before the client finishes its own break, so the block
     * stays invisible until rejoin. Re-sending the real block state a moment later fixes it.
     */
    private void resyncBlock(Player player, Location location) {
        for (long delay : RESYNC_DELAYS_TICKS) {
            plugin.getFoliaLib().getScheduler().runAtLocationLater(location, wrappedTask -> {
                if (!player.isOnline() || !player.getWorld().equals(location.getWorld())) return;
                player.sendBlockChange(location, location.getBlock().getBlockData());
            }, delay);
        }
    }

    @EventHandler
    public void onBreak(BlockBreakEvent e) {
        Player player = e.getPlayer();
        MineBlock block = plugin.getBlockRegistry().get(e.getBlock().getLocation());
        if (block == null) return;

        e.setCancelled(true);
        resyncBlock(player, e.getBlock().getLocation());

        int breakLimit = block.getBreakLimit();
        if (breakLimit < 0) {
            breakLimit = getGlobalBreakLimit();
        }
        if (breakLimit > 0) {
            long last = lastBreak.getOrDefault(player.getUniqueId(), 0L);
            long curr = System.currentTimeMillis();
            if (last + breakLimit > curr) return;
            lastBreak.put(player.getUniqueId(), curr);
        }

        String statusMessage;

        String permission = block.getPermission();
        if (block.hasPermission() && !player.hasPermission(permission))
            statusMessage = plugin.getConfiguration().getLangConfig().getStatusNoPermission();

        else if (isAfk(player))
            statusMessage = plugin.getConfiguration().getLangConfig().getStatusAFK();

        else if (block.getCoolDown().isActive())
            statusMessage = plugin.getConfiguration().getLangConfig().getStatusTimeout();

        else if (!hasValidTool(block, player))
            statusMessage = plugin.getConfiguration().getLangConfig().getStatusInvalidTool();

        else statusMessage = null;

        if (statusMessage != null) {
            getNotificationType().send(player, Colors.colorize(statusMessage));
            player.playSound(e.getBlock().getLocation(), Sound.BLOCK_ANVIL_LAND, 100, 100);
            return;
        }

        block.onBreak(e.getPlayer()).run();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastBreak.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (plugin.getConfiguration().getOptionsConfig().hasOfflineRewards())
            plugin.getFoliaLib().getScheduler().runAsync(wrappedTask -> {
                try {
                    List<String> rewards = plugin.getOfflineRewards().getAndRemoveCommands(e.getPlayer().getUniqueId());
                    if (!rewards.isEmpty()) {
                        plugin.getFoliaLib().getScheduler().runLater(() -> {
                            CommandSender sender = plugin.getServer().getConsoleSender();
                            for (String reward : rewards) {
                                plugin.getServer().dispatchCommand(sender, reward);
                            }
                        }, 0L);
                    }
                } catch (IOException ex) {
                    plugin.getLogger().log(java.util.logging.Level.SEVERE,
                            "Failed to load offline rewards of " + e.getPlayer().getName(), ex);
                }
            });
    }

    private boolean isMineBlock(org.bukkit.block.Block block) {
        return plugin.getBlockRegistry().get(block.getLocation()) != null;
    }

    // A MineBlock must never be destroyed or moved by anything else than a player breaking it.

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(org.bukkit.event.entity.EntityExplodeEvent e) {
        e.blockList().removeIf(this::isMineBlock);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(org.bukkit.event.block.BlockExplodeEvent e) {
        e.blockList().removeIf(this::isMineBlock);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(org.bukkit.event.block.BlockPistonExtendEvent e) {
        if (e.getBlocks().stream().anyMatch(this::isMineBlock)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(org.bukkit.event.block.BlockPistonRetractEvent e) {
        if (e.getBlocks().stream().anyMatch(this::isMineBlock)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBurn(org.bukkit.event.block.BlockBurnEvent e) {
        if (isMineBlock(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(org.bukkit.event.entity.EntityChangeBlockEvent e) {
        if (isMineBlock(e.getBlock())) e.setCancelled(true);
    }

}
