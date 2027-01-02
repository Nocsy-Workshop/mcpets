package fr.nocsy.mcpets.utils;

import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;
import org.yaml.snakeyaml.external.biz.base64Coder.Base64Coder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

public class BukkitSerialization {

    /**
     * Converts the player inventory to a String array of Base64 strings. First string is the content and second string is the armor.
     *
     * @param playerInventory to turn into an array of strings.
     * @return Array of strings: [ main content, armor content ]
     */
    public static String[] playerInventoryToBase64(PlayerInventory playerInventory) throws IllegalStateException {
        //get the main content part, this doesn't return the armor
        String content = toBase64(playerInventory);
        String armor = itemStackArrayToBase64(playerInventory.getArmorContents());

        return new String[] { content, armor };
    }

    /**
     * A method to serialize an {@link ItemStack} array to Base64 String.
     * <p />
     * Based off of {@link #toBase64(Inventory)}.
     *
     * @param items to turn into a Base64 String.
     * @return Base64 string of the items.
     */
    public static String itemStackArrayToBase64(ItemStack[] items) throws IllegalStateException {
        return new InventoryEncoder(items).encode(false);
    }

    /** Encode the existing stream format a stack at a time, on the server thread. */
    public static final class InventoryEncoder {
        private final ItemStack[] items;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final BukkitObjectOutputStream output;
        private int slot;

        private InventoryEncoder(ItemStack[] items) {
            this.items = items;
            try {
                output = new BukkitObjectOutputStream(bytes);
                output.writeInt(items.length);
            } catch (IOException ex) {
                throw new IllegalStateException("Unable to save item stacks.", ex);
            }
        }

        /** Copy all slots together so moving an item between ticks cannot duplicate it. */
        public static InventoryEncoder snapshot(Inventory inventory) {
            ItemStack[] contents = new ItemStack[inventory.getSize()];
            for (int i = 0; i < contents.length; i++) {
                ItemStack item = inventory.getItem(i);
                if (item != null) contents[i] = item.clone();
            }
            return new InventoryEncoder(contents);
        }

        /** Write at most one nonempty stack. Return null until the snapshot is complete. */
        public String encodeNext() {
            return encode(true);
        }

        private String encode(boolean incremental) {
            try {
                while (slot < items.length) {
                    ItemStack item = items[slot++];
                    output.writeObject(item);
                    if (incremental && item != null && slot < items.length) return null;
                }
                output.close();
                return Base64Coder.encodeLines(bytes.toByteArray());
            } catch (IOException ex) {
                throw new IllegalStateException("Unable to save item stacks.", ex);
            }
        }
    }

    /**
     * A method to serialize an inventory to Base64 string.
     * <p />
     * Special thanks to Comphenix in the Bukkit forums or also known
     * as aadnk on GitHub.
     * <a href="https://gist.github.com/aadnk/8138186">Original Source</a>
     *
     * @param inventory to serialize
     * @return Base64 string of the provided inventory
     */
    public static String toBase64(Inventory inventory) throws IllegalStateException {
        return itemStackArrayToBase64(inventory.getContents());
    }

    /**
     * A method to serialize an item to Base64 string.
     * <p />
     * Special thanks to Comphenix in the Bukkit forums or also known
     * as aadnk on GitHub.
     * <a href="https://gist.github.com/aadnk/8138186">Original Source</a>
     *
     * @param item to serialize
     * @return Base64 string of the provided inventory
     */
    public static String toBase64(ItemStack item) throws IllegalStateException {
        try {
            ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
            BukkitObjectOutputStream dataOutput = new BukkitObjectOutputStream(outputStream);

            dataOutput.writeObject(item);

            // Serialize that array
            dataOutput.close();
            return Base64Coder.encodeLines(outputStream.toByteArray());
        }
        catch (Exception e) {
            throw new IllegalStateException("Unable to save item stacks.", e);
        }
    }

    /**
     *
     * A method to get an {@link Inventory} from an encoded, Base64, string.
     * <p />
     * Special thanks to Comphenix in the Bukkit forums or also known
     * as aadnk on GitHub.
     * <a href="https://gist.github.com/aadnk/8138186">Original Source</a>
     *
     * @param data Base64 string of data containing an inventory.
     * @return Inventory created from the Base64 string.
     */
    public static Inventory fromBase64(String data) throws IOException {
        try {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64Coder.decodeLines(data));
            BukkitObjectInputStream dataInput = new BukkitObjectInputStream(inputStream);
            Inventory inventory = Bukkit.getServer().createInventory(null, dataInput.readInt());

            // Read the serialized inventory
            for (int i = 0; i < inventory.getSize(); i++) {
                inventory.setItem(i, (ItemStack) dataInput.readObject());
            }

            dataInput.close();
            return inventory;
        }
        catch (ClassNotFoundException e) {
            throw new IOException("Unable to decode class type.", e);
        }
    }

    /**
     *
     * A method to get an item from an encoded, Base64, string.
     * <p />
     * Special thanks to Comphenix in the Bukkit forums or also known
     * as aadnk on GitHub.
     * <a href="https://gist.github.com/aadnk/8138186">Original Source</a>
     *
     * @param data Base64 string of data containing an inventory.
     * @return item created from the Base64 string.
     */
    public static ItemStack itemFromBase64(String data) throws IOException {
        try {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64Coder.decodeLines(data));
            BukkitObjectInputStream dataInput = new BukkitObjectInputStream(inputStream);

            ItemStack item = (ItemStack) dataInput.readObject();

            dataInput.close();
            return item;
        }
        catch (ClassNotFoundException e) {
            throw new IOException("Unable to decode class type.", e);
        }
    }

    /**
     * Gets an array of ItemStacks from Base64 string.
     * <p />
     * Base off of {@link #fromBase64(String)}.
     *
     * @param data Base64 string to convert to ItemStack array.
     * @return ItemStack array created from the Base64 string.
     */
    public static ItemStack[] itemStackArrayFromBase64(String data) throws IOException {
        try {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64Coder.decodeLines(data));
            BukkitObjectInputStream dataInput = new BukkitObjectInputStream(inputStream);
            ItemStack[] items = new ItemStack[dataInput.readInt()];

            // Read the serialized inventory
            for (int i = 0; i < items.length; i++) {
                items[i] = (ItemStack) dataInput.readObject();
            }

            dataInput.close();
            return items;
        }
        catch (ClassNotFoundException e) {
            throw new IOException("Unable to decode class type.", e);
        }
    }
}
