package de.epiceric.shopchest.utils;

import java.util.HashSet;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import de.epiceric.shopchest.ShopChest;
import de.epiceric.shopchest.shop.Shop;

public class ShopUpdater {

    private final Set<Shop> pendingHologramUpdates = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    // Shop entities are packet-only, so creating them costs no world entities
    private static final int SHOPS_CREATED_PER_TICK = 16;
    // While many shops are still queued, refresh the players of their worlds
    // only every few ticks instead of after each batch.
    private static final int WORLD_UPDATE_INTERVAL_TICKS = 5;
    private final Set<World> worldsToUpdate = new HashSet<>();
    private int ticksSinceWorldUpdate;

    private static class EntityCreation {
        private final World world;
        private final Runnable runnable;

        private EntityCreation(World world, Runnable runnable) {
            this.world = world;
            this.runnable = runnable;
        }
    }


    private final ShopChest plugin;
    private final Queue<EntityCreation> entityCreations = new ConcurrentLinkedQueue<>();
    private boolean running;
    private BukkitTask entityCreationTask;

    public ShopUpdater(ShopChest plugin) {
        this.plugin = plugin;
    }

    /**
     * Start task, except if it is already
     */
    public void start() {
        running = true;
        entityCreationTask = Bukkit.getScheduler().runTaskTimer(plugin, this::processEntityCreations, 1L, 1L);
    }

    /**
     * Stop any running task then start it again
     */
    public void restart() {
        stop();
        start();
    }

    /**
     * Stop task properly
     */
    public void stop() {
        running = false;
        if (entityCreationTask != null) {
            entityCreationTask.cancel();
            entityCreationTask = null;
        }
        entityCreations.clear();
    }

    /**
     * @return whether task is running or not
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Queue a task to update shops for the given player
     *
     * @param player Player to show updates
     */
    public void updateShops(Player player) {
        queue(() -> plugin.getShopUtils().updateShops(player));
    }

    /**
     * Queue a task to update shops for players in the given world
     *
     * @param world World in whose players to show updates
     */
    public void updateShops(World world) {
        queue(() -> {
            for (Player player : world.getPlayers()) {
                plugin.getShopUtils().updateShops(player);
            }
        });
    }

    /**
     * Queue a task to update shops for all players
     */
    public void updateShops() {
        queue(() -> {
            for (Player player : Bukkit.getOnlinePlayers()) {
                plugin.getShopUtils().updateShops(player);
            }
        });
    }

    /**
     * Register a task to run before next loop
     *
     * @param runnable task to run
     */
    public void queue(Runnable runnable) {
        if (Bukkit.isPrimaryThread()) {
            runnable.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, runnable);
        }
    }

    /**
     * Queue Bukkit entity creation so loading many shops does not stall one
     * server tick. The supplied runnable is always invoked on the main thread.
     */
    /**
     * Queue a hologram text update for the next tick. Multiple requests for the
     * same shop within one tick result in a single update.
     * @param shop Shop whose hologram text should be refreshed
     */
    public void queueHologramUpdate(Shop shop) {
        if (pendingHologramUpdates.add(shop) && pendingHologramUpdates.size() == 1) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Shop[] shops = pendingHologramUpdates.toArray(new Shop[0]);
                pendingHologramUpdates.clear();
                for (Shop s : shops) {
                    try {
                        if (s.isCreated()) s.updateHologramText();
                    } catch (RuntimeException e) {
                        plugin.getLogger().warning("Failed to update the hologram of shop #" + s.getID() + ": " + e);
                        plugin.debug(e);
                    }
                }
            });
        }
    }

    public void queueEntityCreation(World world, Runnable runnable) {
        entityCreations.add(new EntityCreation(world, runnable));
    }

    private void processEntityCreations() {
        plugin.getShopUtils().flushThrottledUpdates();

        for (int i = 0; i < SHOPS_CREATED_PER_TICK; i++) {
            EntityCreation creation = entityCreations.poll();
            if (creation == null) {
                break;
            }

            try {
                creation.runnable.run();
            } catch (RuntimeException e) {
                // One broken shop must not stop the remaining creations of this tick
                plugin.getLogger().warning("Failed to create shop entities: " + e);
                plugin.debug(e);
            }
            worldsToUpdate.add(creation.world);
        }

        if (worldsToUpdate.isEmpty()) {
            ticksSinceWorldUpdate = 0;
            return;
        }
        if (!entityCreations.isEmpty() && ++ticksSinceWorldUpdate < WORLD_UPDATE_INTERVAL_TICKS) {
            return;
        }
        ticksSinceWorldUpdate = 0;

        for (World world : worldsToUpdate) {
            for (Player player : world.getPlayers()) {
                plugin.getShopUtils().resetPlayerLocation(player);
                plugin.getShopUtils().updateShops(player);
            }
        }
        worldsToUpdate.clear();
    }
}
