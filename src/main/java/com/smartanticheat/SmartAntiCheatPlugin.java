package com.smartanticheat;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerAnimationType;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class SmartAntiCheatPlugin extends JavaPlugin implements Listener {

    private final Map<UUID, Integer> violations = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Long>> clickTimestamps = new ConcurrentHashMap<>();
    private final Map<UUID, Location> lastValidLocations = new ConcurrentHashMap<>();
    private final Set<UUID> alertsDisabled = ConcurrentHashMap.newKeySet();
    private final MiniMessage miniMessage = MiniMessage.miniMessage();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);

        // Decay VL by 1 every 10 seconds so legit lag spikes don't accumulate forever
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            violations.replaceAll((uuid, vl) -> Math.max(0, vl - 1));
        }, 200L, 200L);

        getLogger().info("SmartAntiCheat v1.0.0 enabled!");
    }

    @Override
    public void onDisable() {
        violations.clear();
        clickTimestamps.clear();
        lastValidLocations.clear();
    }

    private boolean isExempt(Player player) {
        if (player.hasPermission("smartanticheat.bypass")) return true;
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) return true;
        if (getConfig().getBoolean("exempt-bedrock-players", true)) {
            String prefix = getConfig().getString("bedrock-prefix", ".");
            if (!prefix.isEmpty() && player.getName().startsWith(prefix)) {
                return true;
            }
        }
        int maxPing = getConfig().getInt("max-ping-compensation", 250);
        return player.getPing() > maxPing;
    }

    // -------------------------------------------------------------------------
    // Combat Checks: Reach, WallHit, KillAura Angle, AutoClicker
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player attacker)) return;
        if (isExempt(attacker)) return;

        Entity target = event.getEntity();
        Location eye = attacker.getEyeLocation();
        Location targetLoc = target.getLocation().add(0, target.getHeight() * 0.5, 0);

        if (!eye.getWorld().equals(targetLoc.getWorld())) return;

        // 1. Reach check
        if (getConfig().getBoolean("checks.reach.enabled", true)) {
            double maxReach = getConfig().getDouble("checks.reach.max-distance", 3.25);
            // Distance from eye to closest point on target bounding box
            double dist = eye.toVector().distance(
                    target.getBoundingBox().getCenter()
            ) - (Math.max(target.getBoundingBox().getWidthX(), target.getBoundingBox().getWidthZ()) * 0.5);

            if (dist > maxReach) {
                if (getConfig().getBoolean("checks.reach.cancel", true)) {
                    event.setCancelled(true);
                }
                flag(attacker, "Reach", String.format("dist=%.2f", dist), 2);
                return;
            }
        }

        // 2. WallHit check (raytrace blocks between eye and target center)
        if (getConfig().getBoolean("checks.wallhit.enabled", true)) {
            Vector dir = targetLoc.toVector().subtract(eye.toVector());
            double len = dir.length();
            if (len > 0.5) {
                RayTraceResult blockHit = eye.getWorld().rayTraceBlocks(
                        eye, dir.normalize(), len - 0.3, FluidCollisionMode.NEVER, true
                );
                if (blockHit != null && blockHit.getHitBlock() != null && blockHit.getHitBlock().getType().isSolid()) {
                    if (getConfig().getBoolean("checks.wallhit.cancel", true)) {
                        event.setCancelled(true);
                    }
                    flag(attacker, "WallHit", "block=" + blockHit.getHitBlock().getType().name(), 2);
                    return;
                }
            }
        }

        // 3. KillAura Angle check (hitting entities far outside field of view)
        if (getConfig().getBoolean("checks.killaura-angle.enabled", true)) {
            double maxAngle = getConfig().getDouble("checks.killaura-angle.max-angle-degrees", 85.0);
            Vector look = eye.getDirection().normalize();
            Vector toTarget = targetLoc.toVector().subtract(eye.toVector()).normalize();
            double angleDeg = Math.toDegrees(Math.acos(Math.max(-1.0, Math.min(1.0, look.dot(toTarget)))));
            if (eye.distance(targetLoc) > 1.2 && angleDeg > maxAngle) {
                if (getConfig().getBoolean("checks.killaura-angle.cancel", true)) {
                    event.setCancelled(true);
                }
                flag(attacker, "KillAura", String.format("angle=%.1f°", angleDeg), 2);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSwing(PlayerAnimationEvent event) {
        if (event.getAnimationType() != PlayerAnimationType.ARM_SWING) return;
        Player player = event.getPlayer();
        if (isExempt(player)) return;
        if (!getConfig().getBoolean("checks.autoclicker.enabled", true)) return;

        long now = System.currentTimeMillis();
        Deque<Long> clicks = clickTimestamps.computeIfAbsent(player.getUniqueId(), k -> new ArrayDeque<>());
        clicks.addLast(now);
        while (!clicks.isEmpty() && (now - clicks.peekFirst()) > 1000L) {
            clicks.pollFirst();
        }

        int maxCps = getConfig().getInt("checks.autoclicker.max-cps", 18);
        if (clicks.size() > maxCps) {
            if (getConfig().getBoolean("checks.autoclicker.cancel", true)) {
                event.setCancelled(true);
            }
            flag(player, "AutoClicker", "cps=" + clicks.size(), 1);
        }
    }

    // -------------------------------------------------------------------------
    // Block Checks: Block Reach (Scaffold / Nuker)
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        if (isExempt(player)) return;
        if (!getConfig().getBoolean("checks.block-reach.enabled", true)) return;

        double maxDist = getConfig().getDouble("checks.block-reach.max-distance", 5.4);
        double dist = player.getEyeLocation().distance(event.getBlock().getLocation().add(0.5, 0.5, 0.5));
        if (dist > maxDist) {
            if (getConfig().getBoolean("checks.block-reach.cancel", true)) {
                event.setCancelled(true);
            }
            flag(player, "BlockReach", String.format("place=%.2f", dist), 2);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (isExempt(player)) return;
        if (!getConfig().getBoolean("checks.block-reach.enabled", true)) return;

        double maxDist = getConfig().getDouble("checks.block-reach.max-distance", 5.4);
        double dist = player.getEyeLocation().distance(event.getBlock().getLocation().add(0.5, 0.5, 0.5));
        if (dist > maxDist) {
            if (getConfig().getBoolean("checks.block-reach.cancel", true)) {
                event.setCancelled(true);
            }
            flag(player, "BlockReach", String.format("break=%.2f", dist), 2);
        }
    }

    // -------------------------------------------------------------------------
    // Movement Checks: Speed & Jesus
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getWorld() == null || to.getWorld() == null || !from.getWorld().equals(to.getWorld())) return;

        if (isExempt(player) || player.isGliding() || player.isInsideVehicle() || player.getAllowFlight()) {
            lastValidLocations.put(player.getUniqueId(), to.clone());
            return;
        }

        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        double horiz = Math.hypot(dx, dz);

        // Speed check (skip knockback/riptide/elytra/ice bursts via velocity check)
        if (getConfig().getBoolean("checks.speed.enabled", true)) {
            double maxHoriz = getConfig().getDouble("checks.speed.max-horizontal-per-tick", 0.72);
            if (player.hasPotionEffect(PotionEffectType.SPEED)) {
                int amp = player.getPotionEffect(PotionEffectType.SPEED).getAmplifier() + 1;
                maxHoriz += amp * 0.15;
            }
            if (player.getVelocity().length() < 0.45 && horiz > maxHoriz) {
                if (getConfig().getBoolean("checks.speed.setback", true)) {
                    Location safe = lastValidLocations.getOrDefault(player.getUniqueId(), from);
                    event.setTo(safe);
                }
                flag(player, "Speed", String.format("h=%.2f", horiz), 1);
                return;
            }
        }

        // Jesus (WaterWalk) check
        if (getConfig().getBoolean("checks.jesus.enabled", true)) {
            Block at = to.getBlock();
            Block below = to.clone().subtract(0, 0.1, 0).getBlock();
            if (at.getType() == Material.AIR && below.getType() == Material.WATER
                    && !player.isSwimming() && Math.abs(to.getY() - from.getY()) < 0.005 && horiz > 0.28) {
                if (getConfig().getBoolean("checks.jesus.setback", true)) {
                    Location safe = lastValidLocations.getOrDefault(player.getUniqueId(), from);
                    event.setTo(safe);
                }
                flag(player, "Jesus", String.format("h=%.2f", horiz), 1);
                return;
            }
        }

        lastValidLocations.put(player.getUniqueId(), to.clone());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        violations.remove(uuid);
        clickTimestamps.remove(uuid);
        lastValidLocations.remove(uuid);
    }

    // -------------------------------------------------------------------------
    // Violation & Punishment System
    // -------------------------------------------------------------------------

    private void flag(Player player, String check, String detail, int weight) {
        UUID uuid = player.getUniqueId();
        int newVl = violations.merge(uuid, weight, Integer::sum);

        Component alert = Component.text("[SAC] ", NamedTextColor.RED)
                .append(Component.text(player.getName(), NamedTextColor.YELLOW))
                .append(Component.text(" failed ", NamedTextColor.GRAY))
                .append(Component.text(check, NamedTextColor.AQUA))
                .append(Component.text(" (" + detail + ") ", NamedTextColor.DARK_GRAY))
                .append(Component.text("[VL: " + newVl + "]", NamedTextColor.RED));

        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("smartanticheat.alerts") && !alertsDisabled.contains(staff.getUniqueId())) {
                staff.sendMessage(alert);
            }
        }

        if (getConfig().getBoolean("punishment.enabled", true)) {
            int threshold = getConfig().getInt("punishment.vl-threshold", 15);
            if (newVl >= threshold) {
                violations.put(uuid, 0);
                String action = getConfig().getString("punishment.action", "KICK").toUpperCase();
                if (action.equals("BAN")) {
                    String cmd = getConfig().getString("punishment.ban-command", "ban %player% Unfair advantage (%check%)")
                            .replace("%player%", player.getName())
                            .replace("%check%", check);
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                } else {
                    String msg = getConfig().getString("punishment.kick-message", "<red>[AntiCheat] <yellow>Unfair advantage detected (%check%)")
                            .replace("%check%", check);
                    player.kick(miniMessage.deserialize(msg));
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Commands
    // -------------------------------------------------------------------------

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("smartanticheat.admin")) {
            sender.sendMessage(Component.text("No permission.", NamedTextColor.RED));
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            sender.sendMessage(Component.text("SmartAntiCheat config reloaded!", NamedTextColor.GREEN));
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("alerts") && sender instanceof Player p) {
            if (alertsDisabled.remove(p.getUniqueId())) {
                p.sendMessage(Component.text("AntiCheat alerts enabled.", NamedTextColor.GREEN));
            } else {
                alertsDisabled.add(p.getUniqueId());
                p.sendMessage(Component.text("AntiCheat alerts disabled.", NamedTextColor.YELLOW));
            }
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("vl")) {
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target == null) {
                sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
                return true;
            }
            int vl = violations.getOrDefault(target.getUniqueId(), 0);
            sender.sendMessage(Component.text(target.getName() + " current VL: " + vl, NamedTextColor.GOLD));
            return true;
        }

        sender.sendMessage(Component.text("Usage: /sac <alerts|reload|vl <player>>", NamedTextColor.YELLOW));
        return true;
    }
}
