package fr.nocsy.mcpets.data.sql;

import fr.nocsy.mcpets.MCPets;
import fr.nocsy.mcpets.data.config.AbstractConfig;
import fr.nocsy.mcpets.data.inventories.PetInventory;
import fr.nocsy.mcpets.data.livingpets.PetStats;
import lombok.Getter;
import lombok.Setter;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;

public class PlayerDataNoDatabase extends AbstractConfig {

    @Getter
    private static final ConcurrentHashMap<UUID, PlayerDataNoDatabase> cacheMap = new ConcurrentHashMap<>();
    @Getter
    private final UUID uuid;
    @Getter
    @Setter
    public ConcurrentHashMap<String, String> mapOfRegisteredNames = new ConcurrentHashMap<>();
    @Getter
    @Setter
    public ConcurrentHashMap<String, String> mapOfRegisteredInventories = new ConcurrentHashMap<>();
    @Getter
    @Setter
    private String lastActivePet;

    private PlayerDataNoDatabase(UUID uuid) {
        this.uuid = uuid;
        init();
        save();
    }

    public static PlayerDataNoDatabase get(UUID owner) {
        return cacheMap.computeIfAbsent(owner, PlayerDataNoDatabase::new);
    }

    public void init() {
        super.init("PlayerData", uuid.toString() + ".yml");

        if (getConfig().get("Names") == null)
            getConfig().set("Names", new ArrayList<String>());
        if (getConfig().get("Inventories") == null)
            getConfig().set("Inventories", new ArrayList<String>());
        if (getConfig().get("PetStats") == null)
            getConfig().set("PetStats", new ArrayList<String>());
        if (getConfig().get("LastActivePet") == null)
            getConfig().set("LastActivePet", "");

        reload();
    }

    private volatile long revision;
    private volatile long blockedRevision = -1;

    boolean wasBlocked() {
        return blockedRevision == revision;
    }

    @Override
    public void save() {
        PlayerData.captureInventories(uuid, mapOfRegisteredInventories);
        prepareSave(PlayerData.Snapshot.capture(uuid, mapOfRegisteredNames, mapOfRegisteredInventories,
                lastActivePet)).run();
    }

    static void evict(UUID uuid) {
        cacheMap.computeIfPresent(uuid, (key, file) -> {
            synchronized (file) {
                file.revision++;
            }
            return null;
        });
    }

    private static final Set<String> PLAYER_KEYS = Set.of("Names", "Inventories", "PetStats", "LastActivePet");

    private static List<String> entries(Map<String, String> values) {
        return values.entrySet().stream().map(entry -> entry.getKey() + ";" + entry.getValue()).toList();
    }

    synchronized Runnable prepareSave(PlayerData.Snapshot snapshot) {
        getConfig().set("Names", entries(snapshot.names()));
        getConfig().set("Inventories", entries(snapshot.inventories()));
        getConfig().set("PetStats", snapshot.stats());
        getConfig().set("LastActivePet", snapshot.lastActivePet());

        Supplier<String> yaml = detachedYaml();
        Path target = Path.of(getFullPath());
        long version = ++revision;
        return () -> {
            if (version == revision) write(target, yaml.get(), version);
        };
    }

    private Supplier<String> detachedYaml() {
        var source = getConfig();
        var keys = source.getKeys(false);
        if (!PLAYER_KEYS.containsAll(keys)) {
            // Unknown sections can contain live Bukkit objects. Keep them on this thread.
            String yaml = source.saveToString();
            return () -> yaml;
        }

        // Only immutable lists and strings go into this private configuration.
        YamlConfiguration copy = new YamlConfiguration();
        copy.options().setHeader(source.options().getHeader());
        copy.options().setFooter(source.options().getFooter());
        for (String key : keys) {
            copy.set(key, source.get(key));
            copy.setComments(key, source.getComments(key));
            copy.setInlineComments(key, source.getInlineComments(key));
        }
        return copy::saveToString;
    }

    private void write(Path target, String yaml, long version) {
        try {
            Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
            try {
                Files.writeString(temp, yaml);
                replaceFile(temp, target, version);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ex) {
            if (ex instanceof AccessDeniedException && Bukkit.isPrimaryThread()) blockedRevision = version;
            MCPets.getLog().log(Level.SEVERE, "Failed to save pet data for " + uuid, ex);
        }
    }

    private void replaceFile(Path temp, Path target, long version) throws IOException {
        for (int retry = 0; ; retry++) {
            try {
                commitFile(temp, target, version);
                return;
            } catch (AccessDeniedException ex) {
                // A backup reader on Windows can briefly prevent a rename. Release
                // the lock between attempts and never delay the server thread.
                if (retry >= 3 || Bukkit.isPrimaryThread()) throw ex;
                try {
                    Thread.sleep(10L << retry);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    ex.addSuppressed(interrupted);
                    throw ex;
                }
            }
        }
    }

    private synchronized void commitFile(Path temp, Path target, long version) throws IOException {
        // A newer manual save, logout or reload supersedes this snapshot.
        if (version != revision) return;
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    @Override
    public void reload() {
        // Unserialize the pet stats first, coz it influences the inventories
        PetStats.remove(uuid);
        for (String seria : getConfig().getStringList("PetStats")) {
            PetStats stats = PetStats.unserialize(seria);
            if (stats == null)
                continue;
            // A healthy pet must be summonable on the same tick as the first YAML read.
            if (stats.isDead()) {
                stats.launchTimers();
            }
            PetStats.register(stats);
        }

        // Unserialize the names
        mapOfRegisteredNames.clear();
        for (String seria : getConfig().getStringList("Names")) {
            String[] table = seria.split(";");
            String id = table[0];
            String name = table[1];

            mapOfRegisteredNames.put(id, name);
        }

        // Unserialize the inventories
        mapOfRegisteredInventories.clear();
        for (String seria : getConfig().getStringList("Inventories")) {
            String[] table = seria.split(";");
            String id = table[0];
            String seriaInventory = table[1];

            mapOfRegisteredInventories.put(id, seriaInventory);
            PetInventory.unserialize(seria, uuid);
        }
        lastActivePet = getConfig().getString("LastActivePet");
    }
}
