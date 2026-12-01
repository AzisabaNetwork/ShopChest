package de.epiceric.shopchest.nms;

import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.entity.Display.Billboard;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;

import de.epiceric.shopchest.ShopChest;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;

/**
 * One hologram line: a TextDisplay that only exists on the clients it is shown to
 * (see {@link PacketEntity}).
 *
 * The class name is retained to avoid a broad API-breaking rename inside this
 * legacy plugin; it no longer creates ArmorStands.
 */
public class ArmorStandWrapper {
    private static final LegacyComponentSerializer LEGACY_SERIALIZER = LegacyComponentSerializer.legacySection();
    // Legacy hologram locations were the feet of a marker ArmorStand. Its
    // displayed name was about 1.975 blocks above that point; TextDisplay's
    // origin is the text itself. Keeping the lowest hologram line comfortably
    // above the floating item (at Y+0.9) while keeping 3-4 lines under
    // ceiling blocks (at Y+2.0).
    private static final double TEXT_DISPLAY_Y_OFFSET = 2.05;

    private final PacketEntity<TextDisplay> display;
    private Location location;
    private String customName;

    public ArmorStandWrapper(ShopChest plugin, Location location, String customName) {
        this.location = location.clone();
        this.customName = customName;
        Location displayLocation = location.clone().add(0, TEXT_DISPLAY_Y_OFFSET, 0);
        this.display = new PacketEntity<>(displayLocation, TextDisplay.class, textDisplay -> {
            textDisplay.text(LEGACY_SERIALIZER.deserialize(customName));
            textDisplay.setBillboard(Billboard.CENTER);
            // Let normal world geometry occlude shop text. Otherwise a large
            // market leaks every hologram through floors and walls.
            textDisplay.setSeeThrough(false);
            textDisplay.setViewRange(1.0F);
            textDisplay.setShadowed(false);
            textDisplay.setDefaultBackground(false);
        });
    }

    public boolean isValid() {
        return !display.isRemoved();
    }

    public void setVisible(Player player, boolean visible) {
        if (visible) {
            if (!display.isShownTo(player)) display.show(player);
        } else {
            display.hide(player);
        }
    }

    public void setLocation(Location location) {
        this.location = location.clone();
        display.teleport(location.clone().add(0, TEXT_DISPLAY_Y_OFFSET, 0));
    }

    public void setCustomName(String customName) {
        // Dynamic holograms are refreshed on every inventory change; skip
        // re-sending entity metadata when the text did not change.
        if (customName.equals(this.customName)) return;
        this.customName = customName;
        display.getEntity().text(LEGACY_SERIALIZER.deserialize(customName));
        display.sendDataChanges();
    }

    public void remove() {
        display.remove();
    }

    public UUID getUuid() {
        return display.getUniqueId();
    }

    public Location getLocation() {
        return location.clone();
    }

    public String getCustomName() {
        return customName;
    }

}
