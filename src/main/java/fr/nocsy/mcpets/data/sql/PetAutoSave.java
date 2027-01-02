package fr.nocsy.mcpets.data.sql;

import fr.nocsy.mcpets.MCPets;
import fr.nocsy.mcpets.data.config.GlobalConfig;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.logging.Level;

/** Capture live state on the server thread, with at most one batch of writes in flight. */
public final class PetAutoSave extends BukkitRunnable {

    private static final int MAX_PLAYERS_PER_TICK = 8;
    private static final long CAPTURE_BUDGET_NANOS = 2_000_000L;

    private static BukkitTask timer;
    private static PetAutoSave cycle;

    private final Queue<PlayerData> remaining = candidates();
    private PlayerData.Capture pending;
    private volatile boolean writing;

    private PetAutoSave() {
    }

    private static Queue<PlayerData> candidates() {
        Queue<PlayerData> players = new ArrayDeque<>();
        if (GlobalConfig.getInstance().isDatabaseSupport()) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                PlayerData data = PlayerData.getIfLoaded(player.getUniqueId());
                if (data != null) players.add(data);
            }
        } else {
            players.addAll(PlayerData.loadedPlayers());
        }
        return players;
    }

    /** Save the current session before a reload or shutdown, leaving remote SQL players alone. */
    public static void flush() {
        stop();
        for (PlayerData data : candidates()) {
            try {
                data.save();
            } catch (RuntimeException ex) {
                MCPets.getLog().log(Level.SEVERE, "Failed to save pet data for " + data.getUuid(), ex);
            }
        }
    }

    public static void start() {
        stop();
        long delay = (long) GlobalConfig.getInstance().getAutoSave() * 20;
        if (delay <= 0) return;

        timer = Bukkit.getScheduler().runTaskTimer(MCPets.getInstance(), () -> {
            if (cycle != null) return;
            cycle = new PetAutoSave();
            cycle.runTaskTimer(MCPets.getInstance(), 0L, 1L);
        }, delay, delay);
    }

    public static void stop() {
        if (timer != null) timer.cancel();
        if (cycle != null) cycle.cancel();
        timer = null;
        cycle = null;
    }

    @Override
    public void run() {
        if (writing) return;
        if (pending == null && remaining.isEmpty()) {
            cancel();
            cycle = null;
            return;
        }

        List<Runnable> writes = new ArrayList<>();
        long start = System.nanoTime();
        do {
            if (pending == null) pending = remaining.remove().beginCapture();
            try {
                if (pending.isCurrent()) {
                    // Check the time budget between item stacks, even inside one large inventory.
                    if (pending.captureNextStack()) continue;
                    writes.add(pending.finish());
                }
            } catch (RuntimeException ex) {
                MCPets.getLog().log(Level.SEVERE, "Failed to capture pet data for " + pending.owner(), ex);
            }
            pending = null;
        } while ((pending != null || !remaining.isEmpty()) && writes.size() < MAX_PLAYERS_PER_TICK
                && System.nanoTime() - start < CAPTURE_BUDGET_NANOS);

        if (writes.isEmpty()) return;
        writing = true;
        Bukkit.getScheduler().runTaskAsynchronously(MCPets.getInstance(), () -> writeBatch(writes));
    }

    private void writeBatch(List<Runnable> writes) {
        try {
            for (Runnable write : writes) {
                try {
                    write.run();
                } catch (RuntimeException ex) {
                    MCPets.getLog().log(Level.SEVERE, "Failed to save pet data", ex);
                }
            }
        } finally {
            writing = false;
        }
    }
}
