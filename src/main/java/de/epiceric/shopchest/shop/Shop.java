package de.epiceric.shopchest.shop;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import de.epiceric.shopchest.ShopChest;
import de.epiceric.shopchest.config.Config;
import de.epiceric.shopchest.config.HologramFormat;
import de.epiceric.shopchest.config.Placeholder;
import de.epiceric.shopchest.exceptions.ChestNotFoundException;
import de.epiceric.shopchest.exceptions.NotEnoughSpaceException;
import de.epiceric.shopchest.language.LanguageUtils;
import de.epiceric.shopchest.nms.Hologram;
import de.epiceric.shopchest.utils.ItemUtils;
import de.epiceric.shopchest.utils.Utils;

public class Shop {

    public enum ShopType {
        NORMAL,
        ADMIN,
    }

    private static class PreCreateResult {
        private final Inventory inventory;
        private final Chest[] chests;
        private final BlockFace face;

        private PreCreateResult(Inventory inventory, Chest[] chests, BlockFace face) {
            this.inventory = inventory;
            this.chests = chests;
            this.face = face;
        }
    }

    // OfflinePlayer#getName() of an offline vendor reads the user cache; holograms of
    // thousands of shops asked for it on every refresh.
    private static final Map<UUID, String> VENDOR_NAME_CACHE = new ConcurrentHashMap<>();

    private final ShopChest plugin;
    private final OfflinePlayer vendor;
    private final ShopProduct product;
    private final Location location;
    private final double buyPrice;
    private final double sellPrice;
    private final ShopType shopType;

    private boolean created;
    // Prevents queueing the same recreation every tick while it is pending
    private boolean entityCreationQueued;
    // Set when creating the entities threw; stops retrying (and logging) every tick
    private boolean entityCreationFailed;
    private int id;
    private Hologram hologram;
    private Location holoLocation;
    private ShopItem item;
    // Hologram parts that only depend on the product and prices
    private volatile StaticText staticText;
    // Last hologram text and the chest counts it was made from
    private String[] cachedHologramLines;
    private int cachedStock = Integer.MIN_VALUE;
    private int cachedChestSpace = Integer.MIN_VALUE;

    public Shop(int id, ShopChest plugin, OfflinePlayer vendor, ShopProduct product, Location location, double buyPrice, double sellPrice, ShopType shopType) {
        this.id = id;
        this.plugin = plugin;
        this.vendor = vendor;
        this.product = product;
        this.location = location;
        this.buyPrice = buyPrice;
        this.sellPrice = sellPrice;
        this.shopType = shopType;
    }

    public Shop(ShopChest plugin, OfflinePlayer vendor, ShopProduct product, Location location, double buyPrice, double sellPrice, ShopType shopType) {
        this(-1, plugin, vendor, product, location, buyPrice, sellPrice, shopType);
    }

    /**
     * Test if this shop is equals to another
     *
     * @param o Other object to test against
     * @return true if we are sure they are the same, false otherwise
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Shop shop = (Shop) o;

        // id = -1 means temp shop
        return id != -1 && id == shop.id;
    }

    @Override
    public int hashCode() {
        return id != -1 ? id : super.hashCode();
    }

    /**
     * Create the shop
     *
     * @param showConsoleMessages to log exceptions to console
     * @return Whether is was created or not
     */
    public boolean create(boolean showConsoleMessages) {
        if (created) return false;

        plugin.debug("Creating shop (#" + id + ")");

        Block b = location.getBlock();
        if (b.getType() != Material.CHEST && b.getType() != Material.TRAPPED_CHEST) {
            ChestNotFoundException ex = new ChestNotFoundException(String.format("No Chest found in world '%s' at location: %d; %d; %d",
                    b.getWorld().getName(), b.getX(), b.getY(), b.getZ()));
            plugin.getShopUtils().removeShop(this, Config.removeShopOnError);
            if (showConsoleMessages) plugin.getLogger().severe(ex.getMessage());
            plugin.debug("Failed to create shop (#" + id + ")");
            plugin.debug(ex);
            return false;
        } else if ((!ItemUtils.isAir(b.getRelative(BlockFace.UP).getType()))) {
            NotEnoughSpaceException ex = new NotEnoughSpaceException(String.format("No space above chest in world '%s' at location: %d; %d; %d",
                    b.getWorld().getName(), b.getX(), b.getY(), b.getZ()));
            plugin.getShopUtils().removeShop(this, Config.removeShopOnError);
            if (showConsoleMessages) plugin.getLogger().severe(ex.getMessage());
            plugin.debug("Failed to create shop (#" + id + ")");
            plugin.debug(ex);
            return false;
        }

        PreCreateResult preResult = preCreateHologram();

        if (preResult == null) {
            return false;
        }

        // Holograms and item displays are Bukkit entities and must be created
        // on the server thread. Spread creation over several ticks so loading
        // a large number of shops cannot stall the server.
        entityCreationQueued = true;
        plugin.getUpdater().queueEntityCreation(location.getWorld(), () -> {
            entityCreationQueued = false;
            if (!created) return;
            try {
                if (hologram == null || !hologram.exists()) createHologram(preResult);
                if (item == null) createItem();
            } catch (RuntimeException e) {
                onEntityCreationFailed(e);
            }
        });

        created = true;
        return true;
    }

    /**
     * Removes the hologram of the shop
     */
    public void removeHologram() {
        if (hologram != null) {
            plugin.debug("Removing hologram (#" + id + ")");
            hologram.remove();
            hologram = null;
        }
    }

    /**
     * Removes the floating item of the shop
     */
    public void removeItem() {
        if (item != null) {
            plugin.debug("Removing shop item (#" + id + ")");
            item.remove();
            item = null;
        }
    }

    /**
     * <p>Creates the floating item of the shop</p>
     * <b>Call this after {@link #createHologram()}, because it depends on the hologram's location</b>
     */
    private void createItem() {
        plugin.debug("Creating item (#" + id + ")");

        if (holoLocation == null) {
            PreCreateResult preResult = preCreateHologram();
            if (preResult != null) {
                holoLocation = getHologramLocation(preResult.chests, preResult.face);
            } else {
                holoLocation = location.clone().add(0.5, 0, 0.5);
            }
        }

        Location itemLocation = new Location(location.getWorld(), holoLocation.getX(), location.getY() + 0.9, holoLocation.getZ());
        item = new ShopItem(plugin, product.getItemStack(), itemLocation);
    }

    /**
     * Checks if Bukkit entities for hologram and floating item exist and are valid.
     * Recreates them on the server thread if the chunk is loaded and entities are missing or invalid.
     */
    public void checkOrRecreateEntities() {
        if (!created) return;
        World w = location.getWorld();
        if (w == null || !w.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            return;
        }
        if (entityCreationQueued || entityCreationFailed || areEntitiesValid()) {
            return;
        }
        PreCreateResult preResult = preCreateHologram();
        if (preResult == null) return;
        entityCreationQueued = true;
        plugin.getUpdater().queueEntityCreation(w, () -> {
            entityCreationQueued = false;
            if (!created) return;
            try {
                if (!hasValidHologram()) {
                    if (hologram != null) {
                        hologram.remove();
                        hologram = null;
                    }
                    createHologram(preResult);
                }
                if (!hasValidItem()) {
                    if (item != null) {
                        item.remove();
                        item = null;
                    }
                    createItem();
                }
            } catch (RuntimeException e) {
                onEntityCreationFailed(e);
            }
        });
    }

    private void onEntityCreationFailed(RuntimeException e) {
        entityCreationFailed = true;
        World world = location.getWorld();
        plugin.getLogger().warning("Failed to create the hologram/item of shop #" + id + " at "
                + (world == null ? "?" : world.getName()) + " " + location.getBlockX() + "," + location.getBlockY()
                + "," + location.getBlockZ() + " (not retried until the shop is reloaded): " + e);
        plugin.debug(e);
    }

    /**
     * Runs everything that needs to be called synchronously in order
     * to prepare creating the hologram.
     */
    private PreCreateResult preCreateHologram() {
        plugin.debug("Creating hologram (#" + id + ")");

        InventoryHolder ih = getInventoryHolder();

        if (ih == null) return null;

        Chest[] chests = new Chest[2];
        BlockFace face;

        if (ih instanceof DoubleChest) {
            DoubleChest dc = (DoubleChest) ih;
            Chest r = (Chest) dc.getRightSide(false);
            Chest l = (Chest) dc.getLeftSide(false);

            chests[0] = r;
            chests[1] = l;
        } else {
            chests[0] = (Chest) ih;
        }

        face = ((Directional) chests[0].getBlockData()).getFacing();

        return new PreCreateResult(ih.getInventory(), chests, face);
    }

    /**
     * Actually creates the hologram on the server thread.
     */
    private void createHologram(PreCreateResult preResult) {
        ItemStack itemStack = product.getItemStack();
        int stock = Utils.getAmount(preResult.inventory, itemStack);
        int chestSpace = Utils.getFreeSpaceForItem(preResult.inventory, itemStack);
        String[] holoText = getHologramText(stock, chestSpace);
        cachedStock = stock;
        cachedChestSpace = chestSpace;
        cachedHologramLines = holoText;
        holoLocation = getHologramLocation(preResult.chests, preResult.face);
        hologram = new Hologram(plugin, holoText, holoLocation);
    }

    /**
     * Keep the hologram text up to date.
     * <p><b>Has to be called synchronously!</b></p>
     */
    public void updateHologramText() {
        // The hologram is missing while its chunk is unloaded or its creation is still queued
        InventoryHolder holder = getInventoryHolder();
        if (hologram == null || holder == null) return;

        ItemStack itemStack = product.getItemStack();
        Inventory inventory = holder.getInventory();
        int stock = Utils.getAmount(inventory, itemStack);
        int chestSpace = Utils.getFreeSpaceForItem(inventory, itemStack);
        // Nothing the hologram shows has changed
        if (cachedHologramLines != null && stock == cachedStock && chestSpace == cachedChestSpace) return;

        String[] lines = getHologramText(stock, chestSpace);
        cachedStock = stock;
        cachedChestSpace = chestSpace;
        cachedHologramLines = lines;
        String[] currentLines = hologram.getLines();

        for (int i = 0; i < lines.length; i++) {
            hologram.setLine(i, lines[i]);
        }

        // Remove surplus lines from the end; removing by ascending index
        // would shift the list and skip every other line.
        for (int i = currentLines.length - 1; i >= lines.length; i--) {
            hologram.removeLine(i);
        }
    }

    private String[] getHologramText(int stock, int chestSpace) {
        List<String> lines = new ArrayList<>();

        StaticText text = getStaticText();
        String vendorName = getVendorName();

        Map<HologramFormat.Requirement, Object> requirements = new EnumMap<>(HologramFormat.Requirement.class);
        requirements.put(HologramFormat.Requirement.VENDOR, vendorName);
        requirements.put(HologramFormat.Requirement.AMOUNT, getProduct().getAmount());
        requirements.put(HologramFormat.Requirement.ITEM_TYPE, text.itemType);
        requirements.put(HologramFormat.Requirement.ITEM_NAME, text.itemDisplayName);
        requirements.put(HologramFormat.Requirement.HAS_ENCHANTMENT, text.hasEnchantment);
        requirements.put(HologramFormat.Requirement.BUY_PRICE, getBuyPrice());
        requirements.put(HologramFormat.Requirement.SELL_PRICE, getSellPrice());
        requirements.put(HologramFormat.Requirement.HAS_POTION_EFFECT, text.hasPotionEffect);
        requirements.put(HologramFormat.Requirement.IS_MUSIC_DISC, text.isMusicDisc);
        requirements.put(HologramFormat.Requirement.IS_POTION_EXTENDED, text.isExtendedPotion);
        requirements.put(HologramFormat.Requirement.IS_WRITTEN_BOOK, text.isWrittenBook);
        requirements.put(HologramFormat.Requirement.IS_BANNER_PATTERN, text.isBannerPattern);
        requirements.put(HologramFormat.Requirement.ADMIN_SHOP, getShopType() == ShopType.ADMIN);
        requirements.put(HologramFormat.Requirement.NORMAL_SHOP, getShopType() == ShopType.NORMAL);
        requirements.put(HologramFormat.Requirement.IN_STOCK, stock);
        requirements.put(HologramFormat.Requirement.MAX_STACK, text.maxStack);
        requirements.put(HologramFormat.Requirement.CHEST_SPACE, chestSpace);
        requirements.put(HologramFormat.Requirement.DURABILITY, text.durability);

        Map<Placeholder, Object> placeholders = new EnumMap<>(Placeholder.class);
        placeholders.put(Placeholder.VENDOR, vendorName);
        placeholders.put(Placeholder.AMOUNT, getProduct().getAmount());
        placeholders.put(Placeholder.ITEM_NAME, text.localizedItemName);
        placeholders.put(Placeholder.ENCHANTMENT, text.enchantmentString);
        placeholders.put(Placeholder.BUY_PRICE, getBuyPrice());
        placeholders.put(Placeholder.SELL_PRICE, getSellPrice());
        placeholders.put(Placeholder.POTION_EFFECT, text.potionEffectName);
        placeholders.put(Placeholder.MUSIC_TITLE, text.musicTitle);
        placeholders.put(Placeholder.BANNER_PATTERN_NAME, text.bannerPatternName);
        placeholders.put(Placeholder.GENERATION, text.generation);
        placeholders.put(Placeholder.STOCK, stock);
        placeholders.put(Placeholder.MAX_STACK, text.maxStack);
        placeholders.put(Placeholder.CHEST_SPACE, chestSpace);
        placeholders.put(Placeholder.DURABILITY, text.durability);

        int lineCount = plugin.getHologramFormat().getLineCount();

        for (int i = 0; i < lineCount; i++) {
            String format = plugin.getHologramFormat().getFormat(i, requirements, placeholders);
            for (Map.Entry<Placeholder, Object> entry : placeholders.entrySet()) {
                String replace;

                switch (entry.getKey()) {
                    case BUY_PRICE:
                        replace = text.formattedBuyPrice;
                        break;
                    case SELL_PRICE:
                        replace = text.formattedSellPrice;
                        break;
                    default:
                        replace = String.valueOf(entry.getValue());
                }

                format = format.replace(entry.getKey().toString(), replace);
            }

            if (!format.isEmpty()) {
                lines.add(format);
            }
        }

        return lines.toArray(new String[0]);
    }

    private Location getHologramLocation(Chest[] chests, BlockFace face) {
        World w = location.getWorld();
        int x = location.getBlockX();
        int y  = location.getBlockY();
        int z = location.getBlockZ();

        Location holoLocation = new Location(w, x, y, z);

        double deltaY = -0.6;

        if (Config.hologramFixedBottom) deltaY = -0.85;

        if (chests[1] != null) {
            Chest c1 = Utils.getMajorVersion() >= 13 && (face == BlockFace.NORTH || face == BlockFace.EAST) ? chests[1] : chests[0];
            Chest c2 = Utils.getMajorVersion() >= 13 && (face == BlockFace.NORTH || face == BlockFace.EAST) ? chests[0] : chests[1];

            if (holoLocation.equals(c1.getLocation())) {
                if (c1.getX() != c2.getX()) {
                    holoLocation.add(0, deltaY, 0.5);
                } else if (c1.getZ() != c2.getZ()) {
                    holoLocation.add(0.5, deltaY, 0);
                } else {
                    holoLocation.add(0.5, deltaY, 0.5);
                }
            } else {
                if (c1.getX() != c2.getX()) {
                    holoLocation.add(1, deltaY, 0.5);
                } else if (c1.getZ() != c2.getZ()) {
                    holoLocation.add(0.5, deltaY, 1);
                } else {
                    holoLocation.add(0.5, deltaY, 0.5);
                }
            }
        } else {
            holoLocation.add(0.5, deltaY, 0.5);
        }

        holoLocation.add(0, Config.hologramLift, 0);

        return holoLocation;
    }

    /**
     * @return Whether an ID has been assigned to the shop
     */
    public boolean hasId() {
        return id != -1;
    }

    /**
     * <p>Assign an ID to the shop.</p>
     * Only works for the first time!
     * @param id ID to set for this shop
     */
    public void setId(int id) {
        if (this.id == -1) {
            this.id = id;
        }
    }

    /**
     * @return Whether the shop has already been created
     */
    public boolean isCreated() {
        return created;
    }

    /**
     * @return The ID of the shop
     */
    public int getID() {
        return id;
    }

    /**
     * @return Vendor of the shop; probably the creator of it
     */
    public OfflinePlayer getVendor() {
        return vendor;
    }

    /**
     * @return Product the shop sells (or buys)
     */
    public ShopProduct getProduct() {
        return product;
    }

    /**
     * @return Location of (one of) the shop's chest
     */
    public Location getLocation() {
        return location;
    }

    /**
     * @return Buy price of the shop
     */
    public double getBuyPrice() {
        return buyPrice;
    }

    /**
     * @return Sell price of the shop
     */
    public double getSellPrice() {
        return sellPrice;
    }

    /**
     * @return Type of the shop
     */
    public ShopType getShopType() {
        return shopType;
    }

    /**
     * @return Hologram of the shop
     */
    public Hologram getHologram() {
        return hologram;
    }

    /**
     * @return Floating {@link ShopItem} of the shop
     */
    public ShopItem getItem() {
        return item;
    }

    public boolean hasHologram() {
        return hologram != null;
    }

    public boolean hasItem() {
        return item != null;
    }

    public boolean hasValidHologram() {
        return hologram != null && hologram.exists() && hologram.isValid();
    }

    public boolean hasValidItem() {
        return item != null && item.isValid();
    }

    public boolean areEntitiesValid() {
        return hasValidHologram() && hasValidItem();
    }

    /**
     * @return {@link InventoryHolder} of the shop or <b>null</b> if the shop has no chest.
     */
    public InventoryHolder getInventoryHolder() {
        Block b = getLocation().getBlock();

        if (b.getType() == Material.CHEST || b.getType() == Material.TRAPPED_CHEST) {
            Chest chest = (Chest) b.getState(false);
            return chest.getInventory().getHolder(false);
        }

        return null;
    }

    private StaticText getStaticText() {
        StaticText text = staticText;
        if (text == null) {
            staticText = text = new StaticText(this, product.getItemStack());
        }
        return text;
    }

    private String getVendorName() {
        UUID uuid = vendor.getUniqueId();
        String name = VENDOR_NAME_CACHE.get(uuid);
        if (name == null) {
            name = vendor.getName();
            if (name == null) name = uuid.toString();
            VENDOR_NAME_CACHE.put(uuid, name);
        }
        return name;
    }

    /** Keep the cached vendor name current when a player joins (names can change). */
    public static void updateCachedVendorName(Player player) {
        VENDOR_NAME_CACHE.put(player.getUniqueId(), player.getName());
    }

    /** Hologram values that never change for a shop (product and prices are final). */
    private static final class StaticText {
        private final String itemType;
        private final String itemDisplayName;
        private final boolean hasEnchantment;
        private final String enchantmentString;
        private final String localizedItemName;
        private final boolean hasPotionEffect;
        private final String potionEffectName;
        private final boolean isMusicDisc;
        private final String musicTitle;
        private final boolean isBannerPattern;
        private final String bannerPatternName;
        private final String generation;
        private final boolean isExtendedPotion;
        private final boolean isWrittenBook;
        private final int maxStack;
        private final int durability;
        private final String formattedBuyPrice;
        private final String formattedSellPrice;

        private StaticText(Shop shop, ItemStack itemStack) {
            itemType = itemStack.getType() + (itemStack.getDurability() > 0 ? ":" + itemStack.getDurability() : "");
            itemDisplayName = itemStack.hasItemMeta() ? itemStack.getItemMeta().getDisplayName() : null;
            enchantmentString = LanguageUtils.getEnchantmentString(ItemUtils.getEnchantments(itemStack));
            hasEnchantment = !enchantmentString.isEmpty();
            localizedItemName = shop.getProduct().getLocalizedName();
            potionEffectName = LanguageUtils.getPotionEffectName(itemStack);
            hasPotionEffect = ItemUtils.getPotionEffect(itemStack) != null;
            isMusicDisc = itemStack.getType().isRecord();
            musicTitle = LanguageUtils.getMusicDiscName(itemStack.getType());
            isBannerPattern = ItemUtils.isBannerPattern(itemStack);
            bannerPatternName = LanguageUtils.getBannerPatternName(itemStack.getType());
            generation = LanguageUtils.getBookGenerationName(itemStack);
            isExtendedPotion = ItemUtils.isExtendedPotion(itemStack);
            isWrittenBook = itemStack.getType() == Material.WRITTEN_BOOK;
            maxStack = itemStack.getMaxStackSize();
            durability = itemStack.getDurability();
            formattedBuyPrice = shop.plugin.getEconomy().format(shop.getBuyPrice());
            formattedSellPrice = shop.plugin.getEconomy().format(shop.getSellPrice());
        }
    }
}
