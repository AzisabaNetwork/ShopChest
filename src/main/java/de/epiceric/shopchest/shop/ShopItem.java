package de.epiceric.shopchest.shop;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

import de.epiceric.shopchest.ShopChest;
import de.epiceric.shopchest.nms.PacketEntity;

/**
 * The floating item of a shop: a dropped-item entity that only exists on the
 * clients it is shown to (see {@link PacketEntity}), so it is never ticked,
 * picked up or saved by the server.
 */
public class ShopItem {
    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
    private final ItemStack itemStack;
    private final Location location;
    private final PacketEntity<Item> item;

    public ShopItem(ShopChest plugin, ItemStack itemStack, Location location) {
        this.itemStack = itemStack.clone();
        this.location = location.clone();
        this.item = new PacketEntity<>(location, Item.class, entity -> {
            entity.setItemStack(this.itemStack);
            // The client simulates dropped items itself; without this it would let them fall
            entity.setGravity(false);
            entity.setVelocity(new Vector());
        });
    }

    public UUID getEntityUuid() {
        return item.getUniqueId();
    }

    public boolean isValid() {
        return !item.isRemoved();
    }

    public Location getLocation() {
        return location.clone();
    }

    public ItemStack getItemStack() {
        return itemStack.clone();
    }

    public boolean isVisible(Player player) {
        return viewers.contains(player.getUniqueId());
    }

    public void setVisible(Player player, boolean visible) {
        if (visible) {
            if (!item.isShownTo(player)) item.show(player);
        } else {
            item.hide(player);
        }
    }

    public void showPlayer(Player player) {
        showPlayer(player, false);
    }

    public void showPlayer(Player player, boolean force) {
        // Already shown: skip the per-entity canSee() lookups
        if (!viewers.add(player.getUniqueId()) && !force) return;
        setVisible(player, true);
    }

    public void hidePlayer(Player player) {
        hidePlayer(player, false);
    }

    public void hidePlayer(Player player, boolean force) {
        // Entities are hidden by default, so a player it was never shown to
        // needs no work. This used to run for every shop on every move.
        if (!viewers.remove(player.getUniqueId()) && !force) return;
        setVisible(player, false);
    }

    public void resetVisible(Player player) {
        // Also for players who left, so the item is spawned again when they rejoin
        if (viewers.remove(player.getUniqueId())) {
            setVisible(player, false);
        }
    }

    public void remove() {
        viewers.clear();
        item.remove();
    }

    public void resetForPlayer(Player player) {
        hidePlayer(player, true);
        showPlayer(player, true);
    }
}
