package fr.nocsy.mcpets.data.sql;

import fr.nocsy.mcpets.MCPets;
import fr.nocsy.mcpets.data.config.GlobalConfig;
import fr.nocsy.mcpets.data.inventories.PetInventory;
import fr.nocsy.mcpets.data.livingpets.PetStats;
import lombok.Getter;
import lombok.Setter;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class Databases {

    @Getter
    @Setter
    public static MySQLDB mySQL;

    private static String table;
    private static String activeTable;
    private static ConcurrentHashMap<UUID, Object> playerLocks = new ConcurrentHashMap<>();

    // -------------------------------------------------------------------------
    // Active-pet record: remembers the pet a player had active when they quit,
    // used to restore it on the destination server after a Velocity cross-server
    // switch via the dedicated mcpets_active_pet table.
    // -------------------------------------------------------------------------

    private static final String PET_ID_DELIMITER = ",";

    private static final String SKIN_DELIMITER = ":";

    public static class ActivePetRecord {
        private final List<String> petIds;
        private final Map<String, String> skinIds;
        private final long updatedAt;

        public ActivePetRecord(List<String> petIds, Map<String, String> skinIds, long updatedAt) {
            this.petIds = petIds;
            this.skinIds = skinIds;
            this.updatedAt = updatedAt;
        }

        /** All active pet IDs stored in this record (may be multiple). */
        public List<String> getPetIds()  { return petIds; }
        /** Stable skin path id for a given pet ID, or null if the pet had no skin active. */
        public String getSkinId(String petId) { return skinIds.get(petId); }
        public long   getUpdatedAt() { return updatedAt; }
    }

    private static String playerTable() {
        return GlobalConfig.getInstance().getMySQL_Prefix() + "mcpets_player_data";
    }

    public static boolean usesCurrentSettings() {
        GlobalConfig config = GlobalConfig.getInstance();
        return !config.isDisableMySQL() && config.isDatabaseSupport() && mySQL != null
                && mySQL.matches(config) && playerTable().equals(table);
    }

    public static boolean init() {
        if (GlobalConfig.getInstance().isDisableMySQL()) {
            closeConnection();
            MCPets.getInstance().getLogger().info("MySQL is disabled. Flat support will be used.");
            return false;
        }
        MySQLDB next = new MySQLDB(GlobalConfig.getInstance().getMySQL_USER(),
                GlobalConfig.getInstance().getMySQL_PASSWORD(),
                GlobalConfig.getInstance().getMySQL_HOST(),
                GlobalConfig.getInstance().getMySQL_PORT(),
                GlobalConfig.getInstance().getMySQL_DB());
        if (!next.init()) {
            closeConnection();
            MCPets.getInstance().getLogger().info("[Database] Can't initialize MySQL.");
            MCPets.getInstance().getLogger().info("[Database] Will be using YAML support instead (no worry it's not a bug).");
            GlobalConfig.getInstance().setDatabaseSupport(false);
            return false;
        }
        closeConnection();
        setMySQL(next);
        table = playerTable();
        activeTable = GlobalConfig.getInstance().getMySQL_Prefix() + "mcpets_active_pet";
        GlobalConfig.getInstance().setDatabaseSupport(true);
        createSQLTables();
        return true;
    }

    public static void createSQLTables() {
        if (!GlobalConfig.getInstance().isDatabaseSupport())
            return;
        getMySQL().query("CREATE TABLE IF NOT EXISTS " + table + " (id INT NOT NULL AUTO_INCREMENT, uuid TEXT, names TEXT, inventories LONGTEXT, data LONGTEXT, lastActivePet TEXT, primary key (id));");
        getMySQL().query("ALTER TABLE " + table + " MODIFY inventories LONGTEXT, MODIFY data LONGTEXT;");
        ResultSet rs = getMySQL().preparedQuery("SELECT count(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND COLUMN_NAME = 'lastActivePet'",
                GlobalConfig.getInstance().getMySQL_DB(), table);
        try {
            if (rs != null && rs.next() && rs.getInt(1) == 0) {
                 getMySQL().query("ALTER TABLE " + table + " ADD lastActivePet TEXT;");
            }
        } catch (SQLException e) {
            MCPets.getInstance().getLogger().log(Level.SEVERE, "Failed to check lastActivePet column", e);
        }
        createActivePetTable();
    }

    private static void createActivePetTable() {
        getMySQL().query("CREATE TABLE IF NOT EXISTS " + activeTable
                + " (uuid VARCHAR(36) NOT NULL, pet_id VARCHAR(255) NOT NULL,"
                + " updated_at BIGINT NOT NULL, PRIMARY KEY (uuid))");
    }

    public static boolean loadData() {
        if (!GlobalConfig.getInstance().isDatabaseSupport())
            return false;

        ResultSet playerData = getMySQL().query("SELECT * FROM " + table + ";");

        if (playerData == null)
            return true;

        try {
            while (playerData.next()) {
                String uuidStr = playerData.getString("uuid");
                UUID uuid = UUID.fromString(uuidStr);

                synchronized (getLockForPlayer(uuid)) {
                    PlayerData pd = PlayerData.getEmpty(uuid);

                    // Unserialize the pet stats first, coz it influences the inventories
                    PetStats.remove(uuid);

                    for (String seria : playerData.getString("data").split(";;;")) {
                        PetStats stats = PetStats.unserialize(seria);
                        if (stats == null)
                            continue;
                        stats.launchTimers();
                        PetStats.register(stats);
                    }

                    // Unserialize the pet names; strip any legacy __active__ key silently
                    ConcurrentHashMap<String, String> names = unserializeData(playerData, "names");
                    names.remove("__active__");
                    pd.setMapOfRegisteredNames(names);

                    // Unserialize the pet inventories
                    pd.setMapOfRegisteredInventories(unserializeData(playerData, "inventories"));
                    for (String petId : pd.getMapOfRegisteredInventories().keySet()) {
                        String seriaInv = pd.getMapOfRegisteredInventories().get(petId);
                        PetInventory.unserialize(petId + ";" + seriaInv, pd.getUuid());
                    }

                    try {
                        pd.setLastActivePet(playerData.getString("lastActivePet"));
                    } catch (SQLException e) {
                        // Column might not exist yet
                    }
                    PlayerData.getRegisteredData().put(uuid, pd);
                }
            }
        }
        catch (SQLException e1) {
            MCPets.getInstance().getLogger().log(Level.SEVERE, "Failed to load player data from database", e1);
            return false;
        }

        return true;
    }

    private static Object getLockForPlayer(UUID playerUUID) {
        return playerLocks.computeIfAbsent(playerUUID, k -> new Object());
    }

    public static boolean loadData(UUID playerUUID) {
        if (!GlobalConfig.getInstance().isDatabaseSupport())
            return false;

        // Update the SQL query to fetch data for the specific player with the provided UUID
        ResultSet playerData = getMySQL().preparedQuery("SELECT * FROM " + table + " WHERE uuid=?", playerUUID.toString());

        if (playerData == null)
            return true;

        try {
            while (playerData.next()) {
                String uuidStr = playerData.getString("uuid");
                UUID uuid = UUID.fromString(uuidStr);

                synchronized (getLockForPlayer(uuid)) {
                    PlayerData pd = PlayerData.getEmpty(uuid);

                    // Unserialize the pet stats first, coz it influences the inventories
                    PetStats.remove(uuid);

                    for (String seria : playerData.getString("data").split(";;;")) {
                        PetStats stats = PetStats.unserialize(seria);
                        if (stats == null)
                            continue;
                        stats.launchTimers();
                        PetStats.register(stats);
                    }

                    // Unserialize the pet names; strip any legacy __active__ key silently
                    ConcurrentHashMap<String, String> names = unserializeData(playerData, "names");
                    names.remove("__active__");
                    pd.setMapOfRegisteredNames(names);

                    // Unserialize the pet inventories
                    pd.setMapOfRegisteredInventories(unserializeData(playerData, "inventories"));
                    for (String petId : pd.getMapOfRegisteredInventories().keySet()) {
                        String seriaInv = pd.getMapOfRegisteredInventories().get(petId);
                        PetInventory.unserialize(petId + ";" + seriaInv, pd.getUuid());
                    }

                    try {
                        pd.setLastActivePet(playerData.getString("lastActivePet"));
                    } catch (SQLException e) {
                        // Column might not exist yet
                    }
                    PlayerData.getRegisteredData().put(uuid, pd);
                }
            }
        }
        catch (SQLException e1) {
            MCPets.getInstance().getLogger().log(Level.SEVERE, "Failed to load player data for " + playerUUID, e1);
            return false;
        }
        return true;
    }

    public static void saveData() {
        if (!GlobalConfig.getInstance().isDatabaseSupport()) return;
        // Players leave the cache on quit. A full save must preserve those rows.
        PlayerData.loadedPlayers().forEach(PlayerData::save);
    }

    public static void savePlayerData(UUID playerUUID) {
        if (!GlobalConfig.getInstance().isDatabaseSupport()) return;
        PlayerData player = PlayerData.getIfLoaded(playerUUID);
        if (player != null) player.save();
    }

    static Runnable prepareSave(PlayerData player, PlayerData.Snapshot snapshot, long revision) {
        UUID uuid = player.getUuid();
        MySQLDB connection = getMySQL();
        return () -> {
            if (!player.isCurrentSave(revision)) return;
            String names = buildStringSerialized(snapshot.names());
            String inventories = buildStringSerialized(snapshot.inventories());
            String stats = String.join(";;;", snapshot.stats());
            String lastActivePet = snapshot.lastActivePet();
            synchronized (getLockForPlayer(uuid)) {
                if (connection != getMySQL() || !player.isCurrentSave(revision)) return;
                try {
                    // The existing schema has no unique key on uuid. Update in place so a
                    // failed insert cannot leave the player without a row.
                    int matched = connection.update("UPDATE " + table
                                    + " SET names=?, inventories=?, data=?, lastActivePet=? WHERE uuid=?",
                            names, inventories, stats, lastActivePet, uuid.toString());
                    if (matched == 0) {
                        connection.update("INSERT INTO " + table
                                        + " (uuid, names, inventories, data, lastActivePet) "
                                        + "SELECT ?, ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM " + table + " WHERE uuid=?)",
                                uuid.toString(), names, inventories, stats, lastActivePet, uuid.toString());
                    }
                } catch (SQLException ex) {
                    MCPets.getLog().log(Level.SEVERE, "Failed to save pet data for " + uuid, ex);
                }
            }
        };
    }

    // -------------------------------------------------------------------------
    // Active-pet persistence for Velocity cross-server switching
    // -------------------------------------------------------------------------

    /**
     * Upsert the active pets for a player into the dedicated table.
     * Each entry is stored as "petId:skinPathId" (or just "petId" if no skin),
     * comma-delimited in the pet_id column.
     */
    public static void saveActivePet(UUID uuid, List<String> petIds, Map<String, String> skinIds) {
        if (!GlobalConfig.getInstance().isDatabaseSupport()) return;
        final List<String> entries = new ArrayList<>();
        for (String petId : petIds) {
            String skinId = skinIds != null ? skinIds.get(petId) : null;
            entries.add(skinId != null ? petId + SKIN_DELIMITER + skinId : petId);
        }
        String joined = String.join(PET_ID_DELIMITER, entries);
        long now = System.currentTimeMillis();
        getMySQL().preparedQuery(
                "INSERT INTO " + activeTable + " (uuid, pet_id, updated_at) VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE pet_id=?, updated_at=?",
                uuid.toString(), joined, now, joined, now);
    }

    /**
     * Load the active-pet record for a player, or null if none exists.
     * Called on join to check whether the player arrived via a cross-server switch.
     */
    public static ActivePetRecord loadActivePet(UUID uuid) {
        if (!GlobalConfig.getInstance().isDatabaseSupport()) return null;
        ResultSet rs = getMySQL().preparedQuery(
                "SELECT pet_id, updated_at FROM " + activeTable + " WHERE uuid=?",
                uuid.toString());
        if (rs == null) return null;
        try {
            if (rs.next()) {
                String raw = rs.getString("pet_id");
                if (raw == null) return null;
                List<String> ids = new ArrayList<>();
                Map<String, String> skinIds = new HashMap<>();
                for (String entry : raw.split(PET_ID_DELIMITER)) {
                    entry = entry.trim();
                    if (entry.isEmpty()) continue;
                    if (entry.contains(SKIN_DELIMITER)) {
                        String[] parts = entry.split(SKIN_DELIMITER, 2);
                        ids.add(parts[0]);
                        skinIds.put(parts[0], parts[1]);
                    } else {
                        ids.add(entry);
                    }
                }
                return new ActivePetRecord(ids, skinIds, rs.getLong("updated_at"));
            }
        } catch (SQLException e) {
            MCPets.getInstance().getLogger().log(Level.SEVERE, "Failed to load active pet record for " + uuid, e);
        }
        return null;
    }

    /**
     * Delete the active-pet record for a player once it has been consumed
     * (pet spawned on destination) or when it is no longer needed.
     */
    public static void clearActivePet(UUID uuid) {
        if (!GlobalConfig.getInstance().isDatabaseSupport()) return;
        getMySQL().preparedQuery("DELETE FROM " + activeTable + " WHERE uuid=?", uuid.toString());
    }

    public static void closeConnection() {
        if (!GlobalConfig.getInstance().isDatabaseSupport())
            return;

        mySQL.close();
        mySQL = null;
        GlobalConfig.getInstance().setDatabaseSupport(false);
    }

    private static String buildStringSerialized(Map<String, String> map) {
        StringJoiner values = new StringJoiner(";;;");
        map.forEach((id, value) -> values.add(id + ";;" + value));
        return values.toString();
    }

    public static ConcurrentHashMap<String, String> unserializeData(ResultSet resultSet, String targetedColumn) throws SQLException {
        String targetedResults = resultSet.getString(targetedColumn);
        ConcurrentHashMap<String, String> outputMap = new ConcurrentHashMap<>();

        String[] seriaTable = targetedResults.split(";;;");

        for (String seriaContents : seriaTable) {
            // treats the case in which input is empty or wrongly formatted
            if (seriaContents == null || !seriaContents.contains(";;"))
                continue;

            String[] seriaData = seriaContents.split(";;");
            try {
                String pet_id = seriaData[0];
                String content = seriaData[1];
                outputMap.put(pet_id, content);
            }
            catch (IndexOutOfBoundsException ex) {
                MCPets.getInstance().getLogger().log(Level.SEVERE, "[Database] Index out of bound for deserialization: " + seriaContents, ex);
            }
        }

        return outputMap;
    }
}
