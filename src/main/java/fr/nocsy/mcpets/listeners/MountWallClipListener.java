package fr.nocsy.mcpets.listeners;

import fr.nocsy.mcpets.MCPets;
import fr.nocsy.mcpets.data.Pet;
import fr.nocsy.mcpets.data.config.Language;
import fr.nocsy.mcpets.utils.Utils;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.util.BoundingBox;

/**
 * Return riders to their starting position if mounting puts them inside a block.
 */
public class MountWallClipListener implements Listener {

    private static final double MAX_SEAT_DIP = 1.0 / 8.0;

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onMount(final EntityMountEvent event) {
        if (!(event.getEntity() instanceof final Player player))
            return;

        final Entity mount = event.getMount();
        final Pet pet = Pet.getFromEntity(mount);
        if (pet == null)
            return;

        final Location start = player.getLocation();
        final BoundingBox before = player.getBoundingBox();
        // Space may have changed since the mount spawned, especially during the AutoRide delay.
        if (!Utils.isMountSpaceClear(start.getWorld(), before)) {
            event.setCancelled(true);
            Language.NOT_ENOUGH_MOUNT_SPACE.sendMessage(player);
            return;
        }

        Bukkit.getScheduler().runTaskLater(MCPets.getInstance(), () -> {
            if (!player.isOnline() || player.isDead() || player.getWorld() != start.getWorld())
                return;
            // The mount attempt may have been denied, or the player may already have left.
            if (!pet.isCurrentMob(mount) ||
                    (!mount.equals(player.getVehicle()) && !pet.hasMount(player)))
                return;

            final BoundingBox rider = player.getBoundingBox();
            // A low ceiling can force a crouch before this check. Preserve the original headroom.
            final double headroom = Math.max(0, before.getHeight() - rider.getHeight());
            // Allow an animated seat to dip slightly below the starting floor only.
            final double dip = before.getMinY() - rider.getMinY();
            final double allowance = dip > 0 && dip <= MAX_SEAT_DIP ? dip : 0;
            rider.expand(0, -allowance, 0, 0, headroom, 0);

            if (Utils.isMountSpaceClear(player.getWorld(), rider))
                return;

            pet.dismount(player);
            if (mount.equals(player.getVehicle()))
                player.leaveVehicle();
            if (Utils.isMountSpaceClear(start.getWorld(), before))
                player.teleport(start);
            Language.NOT_ENOUGH_MOUNT_SPACE.sendMessage(player);
        }, 2L);
    }
}
