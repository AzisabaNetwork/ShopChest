package de.epiceric.shopchest.nms;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;

/**
 * An entity that only exists on the clients it is shown to.
 * <p>
 * The entity object is created with {@link org.bukkit.RegionAccessor#createEntity} and never
 * added to the world, so the server does not tick, track, collide or save it. Its Bukkit
 * wrapper is still used to set the data (text, item, billboard, ...), and that data is sent
 * to each viewer as spawn/metadata packets. Thousands of shops therefore cost no entities.
 * <p>
 * Must be used on the server thread.
 */
public class PacketEntity<T extends Entity> {
    private final T bukkit;
    private final net.minecraft.world.entity.Entity handle;
    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
    private boolean removed;

    public PacketEntity(Location location, Class<T> type, java.util.function.Consumer<T> setup) {
        this.bukkit = location.getWorld().createEntity(location, type);
        this.handle = ((CraftEntity) bukkit).getHandle();
        setup.accept(bukkit);
        // Everything set so far is sent with the spawn; only later changes are "dirty"
        handle.getEntityData().packDirty();
    }

    /** @return The unspawned Bukkit entity; changes to it are sent with {@link #sendDataChanges()} */
    public T getEntity() {
        return bukkit;
    }

    public int getEntityId() {
        return handle.getId();
    }

    public UUID getUniqueId() {
        return handle.getUUID();
    }

    public boolean isRemoved() {
        return removed;
    }

    public boolean isShownTo(Player player) {
        return viewers.contains(player.getUniqueId());
    }

    /** Spawns the entity for the player (again, if it was already shown). */
    public void show(Player player) {
        if (removed || !player.isOnline()) return;
        if (!player.getWorld().equals(bukkit.getWorld())) return;
        viewers.add(player.getUniqueId());
        send(player, new ClientboundAddEntityPacket(handle.getId(), handle.getUUID(),
                handle.getX(), handle.getY(), handle.getZ(), handle.getXRot(), handle.getYRot(),
                handle.getType(), 0, Vec3.ZERO, handle.getYHeadRot()));
        List<SynchedEntityData.DataValue<?>> data = handle.getEntityData().getNonDefaultValues();
        if (data != null && !data.isEmpty()) {
            send(player, new ClientboundSetEntityDataPacket(handle.getId(), data));
        }
    }

    /** Despawns the entity for the player, if it was shown to them (nothing is sent to offline players). */
    public void hide(Player player) {
        if (!viewers.remove(player.getUniqueId())) return;
        if (player.isOnline()) send(player, new ClientboundRemoveEntitiesPacket(handle.getId()));
    }

    /** Sends the data changed on {@link #getEntity()} since the last call to all viewers. */
    public void sendDataChanges() {
        List<SynchedEntityData.DataValue<?>> dirty = handle.getEntityData().packDirty();
        if (dirty == null || dirty.isEmpty() || removed) return;
        broadcast(new ClientboundSetEntityDataPacket(handle.getId(), dirty));
    }

    public void teleport(Location location) {
        handle.setPos(location.getX(), location.getY(), location.getZ());
        if (removed) return;
        broadcast(ClientboundTeleportEntityPacket.teleport(handle.getId(), PositionMoveRotation.of(handle), Set.of(), false));
    }

    /** Despawns the entity for every viewer. It cannot be shown again. */
    public void remove() {
        if (removed) return;
        removed = true;
        broadcast(new ClientboundRemoveEntitiesPacket(handle.getId()));
        viewers.clear();
    }

    private void broadcast(Packet<?> packet) {
        for (UUID uuid : viewers) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null) {
                viewers.remove(uuid);
                continue;
            }
            send(player, packet);
        }
    }

    private static void send(Player player, Packet<?> packet) {
        ((CraftPlayer) player).getHandle().connection.send(packet);
    }
}
