package fr.nocsy.mcpets.data.sql;

import fr.nocsy.mcpets.MCPets;
import fr.nocsy.mcpets.data.config.GlobalConfig;
import fr.nocsy.mcpets.data.inventories.PetInventory;
import fr.nocsy.mcpets.data.livingpets.PetStats;
import fr.nocsy.mcpets.utils.BukkitSerialization.InventoryEncoder;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class PlayerData {

    @Getter
    private static final ConcurrentHashMap<UUID, PlayerData> registeredData = new ConcurrentHashMap<>();

    @Getter
    @Setter
    private ConcurrentHashMap<String, String> mapOfRegisteredNames = new ConcurrentHashMap<>();
    @Getter
    @Setter
    private ConcurrentHashMap<String, String> mapOfRegisteredInventories = new ConcurrentHashMap<>();
    @Getter
    @Setter
    private ConcurrentHashMap<String, String> mapOfRegisteredPetStats = new ConcurrentHashMap<>();

    @Getter
    @Setter
    private String lastActivePet;

    @Setter
    @Getter
    private UUID uuid;

    private final AtomicLong saveRevision = new AtomicLong();

    private static final String ACTIVE_PET_SKIN_DELIMITER = ":";

    private PlayerData(UUID uuid) {
        this.uuid = uuid;
    }

    public static boolean isRegistered(UUID player) {
        return registeredData.containsKey(player);
    }

    static Collection<PlayerData> loadedPlayers() {
        return Collections.unmodifiableCollection(registeredData.values());
    }

    public static PlayerData getIfLoaded(UUID owner) {
        return registeredData.get(owner);
    }

    public static PlayerData get(UUID owner) {
        PlayerData existing = getIfLoaded(owner);
        if (existing != null) return existing;

        PlayerData data = new PlayerData(owner);
        if (!GlobalConfig.getInstance().isDatabaseSupport()) {
            PlayerDataNoDatabase file = PlayerDataNoDatabase.get(owner);
            data.setMapOfRegisteredNames(file.getMapOfRegisteredNames());
            data.setMapOfRegisteredInventories(file.getMapOfRegisteredInventories());
            data.setLastActivePet(file.getLastActivePet());
        }
        PlayerData previous = registeredData.putIfAbsent(owner, data);
        return previous == null ? data : previous;
    }

    public static PlayerData getEmpty(UUID owner) {
        return new PlayerData(owner);
    }

    public static String encodeActivePet(String petId, String skinPathId) {
        if (petId == null)
            petId = "";
        return (skinPathId == null || skinPathId.isEmpty())
                ? petId
                : petId + ACTIVE_PET_SKIN_DELIMITER + skinPathId;
    }

    public static String decodeActivePetId(String value) {
        if (value == null)
            return null;
        int idx = value.indexOf(ACTIVE_PET_SKIN_DELIMITER);
        return idx < 0 ? value : value.substring(0, idx);
    }

    public static String decodeActiveSkinId(String value) {
        if (value == null)
            return null;
        int idx = value.indexOf(ACTIVE_PET_SKIN_DELIMITER);
        return idx < 0 ? null : value.substring(idx + ACTIVE_PET_SKIN_DELIMITER.length());
    }

    public static void saveDB() {
        if(GlobalConfig.getInstance().isDatabaseSupport())
            Databases.saveData();
        else {
            for (PlayerDataNoDatabase file : PlayerDataNoDatabase.getCacheMap().values()) {
                PlayerData data = registeredData.get(file.getUuid());
                if (data != null) data.save();
                else file.save();
            }
        }
    }

    public static void reloadAllPlayerData() {
        Databases.loadData();
    }

    /**
     * Register the Pet inventory for future save
     */
    public void setPetInventory(PetInventory petInventory) {
        mapOfRegisteredInventories.put(petInventory.getPetId(), petInventory.serialize());
    }

    /** Only immutable strings cross from the game state to the storage worker. */
    record Snapshot(Map<String, String> names, Map<String, String> inventories,
                    List<String> stats, String lastActivePet) {
        static Snapshot capture(UUID owner, Map<String, String> names, Map<String, String> inventories,
                                String lastActivePet) {
            return new Snapshot(Map.copyOf(names), Map.copyOf(inventories),
                    PetStats.getPetStats(owner).stream().map(PetStats::serialize).toList(),
                    lastActivePet == null ? "" : lastActivePet);
        }
    }

    private static List<PetInventory> inventories(UUID owner) {
        Map<String, PetInventory> live = PetInventory.getPetInventories().get(owner);
        return live == null ? List.of() : new ArrayList<>(live.values());
    }

    static void captureInventories(UUID owner, Map<String, String> target) {
        for (PetInventory inventory : inventories(owner)) {
            target.put(inventory.getPetId(), inventory.serialize());
        }
    }

    public void save() {
        captureInventories(uuid, mapOfRegisteredInventories);
        prepareWrite().run();
    }

    /** The inventory close event has already captured the changed inventory. */
    public void saveAfterInventoryClose() {
        Runnable write = prepareWrite();
        Bukkit.getScheduler().runTaskAsynchronously(MCPets.getInstance(), write);
    }

    Capture beginCapture() {
        return new Capture();
    }

    /** A large collection can span several ticks. Never finish a superseded capture. */
    final class Capture {
        private final long revision = saveRevision.get();
        private final Iterator<PetInventory> remaining = inventories(uuid).iterator();
        private InventoryEncoder encoder;
        private String petId;
        private String previous;

        boolean isCurrent() {
            return isCurrentSave(revision);
        }

        boolean captureNextStack() {
            if (encoder == null) {
                if (!remaining.hasNext()) return false;
                PetInventory inventory = remaining.next();
                petId = inventory.getPetId();
                previous = mapOfRegisteredInventories.get(petId);
                encoder = InventoryEncoder.snapshot(inventory.getInventory());
            }

            String encoded = encoder.encodeNext();
            if (encoded != null) {
                // Check identity. A skill can drop the items and store a new empty
                // inventory with the same encoded contents as the old empty one.
                mapOfRegisteredInventories.compute(petId, (key, value) -> value == previous ? encoded : value);
                encoder = null;
            }
            return true;
        }

        Runnable finish() {
            return prepareWrite();
        }

        UUID owner() {
            return uuid;
        }
    }

    private Runnable prepareWrite() {
        Snapshot snapshot = Snapshot.capture(uuid, mapOfRegisteredNames, mapOfRegisteredInventories, lastActivePet);
        long revision = saveRevision.incrementAndGet();
        if (GlobalConfig.getInstance().isDatabaseSupport()) {
            return Databases.prepareSave(this, snapshot, revision);
        }

        PlayerDataNoDatabase file = PlayerDataNoDatabase.get(uuid);
        file.setMapOfRegisteredNames(mapOfRegisteredNames);
        file.setMapOfRegisteredInventories(mapOfRegisteredInventories);
        file.setLastActivePet(lastActivePet);
        return file.prepareSave(snapshot);
    }

    boolean isCurrentSave(long revision) {
        return registeredData.get(uuid) == this && saveRevision.get() == revision;
    }

    public static void initAll() {
        if (GlobalConfig.getInstance().isDatabaseSupport()) {
            Databases.loadData();
        }
        else {
            PlayerDataNoDatabase.getCacheMap().values().forEach(PlayerDataNoDatabase::reload);
        }
    }

    /** Discard the old storage session after its final save, before opening a different one. */
    public static void clearStorageCache() {
        for (UUID owner : registeredData.keySet()) remove(owner);
    }

    /** Keep the latest changes available if a backup briefly locks the file at logout. */
    public static void disconnect(UUID owner) {
        PlayerData data = getIfLoaded(owner);
        if (data != null) {
            data.save();
            PlayerDataNoDatabase file = PlayerDataNoDatabase.getCacheMap().get(owner);
            MCPets plugin = MCPets.getInstance();
            if (file != null && file.wasBlocked() && plugin.isEnabled()) {
                Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (getIfLoaded(owner) != data) return;
                    data.save();
                    if (Bukkit.getPlayer(owner) == null && !file.wasBlocked()) remove(owner);
                }, 2L);
                return;
            }
        }
        remove(owner);
    }

    public static void remove(UUID uuid) {
        registeredData.remove(uuid);
        PlayerDataNoDatabase.evict(uuid);
        PetInventory.removePlayer(uuid);
        PetStats.remove(uuid);
    }

    public static void reloadAll(UUID uuid) {
        if (GlobalConfig.getInstance().isDatabaseSupport()) {
            Databases.loadData(uuid);
        }
        else {
            PlayerDataNoDatabase.get(uuid).reload();
        }
    }

    public void reload() {
        if (!Databases.loadData()) {
            PlayerDataNoDatabase.get(uuid).reload();
        }
    }
}
