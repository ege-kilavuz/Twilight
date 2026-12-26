/* Copyright (c) 2026 siberanka. Twilight License (PolyForm Noncommercial 1.0.0 + terms), see LICENSE. */
package com.siberanka.twilight.integration.mob;

import com.siberanka.twilight.integration.proxy.ProxyPackChannel;
import com.siberanka.twilight.protocol.EntityWire;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Trident;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Backend half of native mob skins and custom trident projectiles on a proxy: reads the pack's
 * {@code mob_skins} and {@code trident-projectiles} catalogs, watches the real Bukkit entities and
 * sends the selected property values / projectile actor state to twilight-proxy over the signed
 * plugin channel. The proxy applies them to its Geyser sessions.
 */
public final class ProxyEntityStateBridge implements Listener, AutoCloseable {
    private static final int REFRESH_PER_RUN = 64;
    private static final long CHECK_INTERVAL_NANOS = 1_000_000_000L;

    private static final class TrackedMob {
        final UUID uuid;
        final Map<String, Integer> sent = new HashMap<>();
        long lastCheck;
        TrackedMob(UUID uuid) { this.uuid = uuid; }
    }

    private static final class TrackedTrident {
        final UUID uuid;
        int variant;
        float yaw, elevation;
        int ticks;
        long lastCheck;
        TrackedTrident(UUID uuid) { this.uuid = uuid; }
    }

    private final Plugin plugin;
    private final Path pack;
    private final ProxyPackChannel channel;
    private final Map<UUID, TrackedMob> mobs = new ConcurrentHashMap<>();
    private final Map<UUID, TrackedTrident> tridents = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean reloading = new AtomicBoolean();
    private volatile MobSkinCatalog mobCatalog = new MobSkinCatalog(Map.of());
    private volatile TridentProjectileBridge.Catalog tridentCatalog =
            new TridentProjectileBridge.Catalog(Map.of(), false);
    private volatile long packModified = Long.MIN_VALUE;
    private org.bukkit.scheduler.BukkitTask task;

    private ProxyEntityStateBridge(Plugin plugin, Path pack, ProxyPackChannel channel) {
        this.plugin = plugin;
        this.pack = pack;
        this.channel = channel;
    }

    /** Starts when a pack exists; reads the catalogs lazily so a later build is picked up. */
    public static ProxyEntityStateBridge start(Plugin plugin, Path pack, ProxyPackChannel channel) {
        if (channel == null) return null;
        ProxyEntityStateBridge bridge = new ProxyEntityStateBridge(plugin, pack, channel);
        Bukkit.getPluginManager().registerEvents(bridge, plugin);
        bridge.reload();
        bridge.task = Bukkit.getScheduler().runTaskTimer(plugin, bridge::tick, 20L, 2L);
        plugin.getLogger().info("Proxy entity state bridge active: native mob skins and custom trident projectiles"
                + " are selected on this server and sent to twilight-proxy.");
        return bridge;
    }

    private void reload() {
        if (!reloading.compareAndSet(false, true)) return;
        try {
            if (!Files.isRegularFile(pack)) return;
            long modified = Files.getLastModifiedTime(pack).toMillis();
            if (modified == packModified) return;
            MobSkinCatalog mobs = MobSkinCatalog.read(pack);
            TridentProjectileBridge.Catalog tridents = TridentProjectileBridge.readCatalog(pack);
            mobCatalog = mobs;
            tridentCatalog = tridents;
            packModified = modified;
            // The new catalogs may select differently; resend all current states.
            this.mobs.values().forEach(state -> state.sent.clear());
            this.tridents.values().forEach(state -> { state.variant = -1; state.ticks = 0; });
        } catch (IOException | RuntimeException failure) {
            plugin.getLogger().warning("Could not read proxy entity state catalogs from the Twilight pack: " + failure.getMessage());
        } finally {
            reloading.set(false);
        }
    }

    private void track(Entity entity) {
        if (!(entity instanceof LivingEntity) && !(entity instanceof Trident)) return;
        UUID uuid = entity.getUniqueId();
        if (entity instanceof Trident) {
            if (tridentCatalog.selectors().isEmpty()) return;
            tridents.putIfAbsent(uuid, new TrackedTrident(uuid));
        } else {
            String type = type(entity);
            if (mobCatalog.channels(type).isEmpty()) return;
            mobs.putIfAbsent(uuid, new TrackedMob(uuid));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(EntitySpawnEvent event) {
        if (closed.get()) return;
        reload();
        track(event.getEntity());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (closed.get()) return;
        reload();
        for (Entity entity : event.getEntities()) track(entity);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) untrack(entity.getUniqueId());
    }

    private void untrack(UUID uuid) {
        boolean removed = mobs.remove(uuid) != null || tridents.remove(uuid) != null;
        if (removed) send(List.of(new EntityWire.Remove(uuid)));
    }

    private static String type(Entity entity) {
        return entity.getType().getKey().toString().toLowerCase(java.util.Locale.ROOT);
    }

    private void tick() {
        if (closed.get() || !plugin.isEnabled()) return;
        reload();
        if (mobCatalog.isEmpty() && tridentCatalog.selectors().isEmpty()) return;
        long now = System.nanoTime();
        List<EntityWire.Op> ops = new ArrayList<>();
        int budget = REFRESH_PER_RUN;
        Iterator<TrackedMob> mobIterator = mobs.values().iterator();
        while (mobIterator.hasNext() && budget > 0) {
            TrackedMob state = mobIterator.next();
            if (now - state.lastCheck < CHECK_INTERVAL_NANOS) continue;
            state.lastCheck = now;
            budget--;
            Entity entity = Bukkit.getEntity(state.uuid);
            if (entity == null || !entity.isValid() || !(entity instanceof LivingEntity living)) {
                if (entity == null) { mobIterator.remove(); state.sent.clear(); }
                continue;
            }
            MobSkinCatalog catalog = mobCatalog;
            List<String> channels = catalog.channels(type(living));
            if (channels.isEmpty()) continue;
            String variant = MobSkinBridge.variant(living);
            String biome = MobSkinBridge.biome(living);
            var tags = living.getScoreboardTags();
            for (String channel : channels) {
                MobSkinCatalog.Mob mob = catalog.mobs().get(channel);
                if (mob == null) continue;
                int selected = mob.select(state.uuid, variant, biome, tags);
                Integer previous = state.sent.put(channel, selected);
                if (previous == null || previous != selected) {
                    ops.add(new EntityWire.Property(state.uuid, mob.bedrock(), mob.property(), selected));
                }
            }
            if (ops.size() >= EntityWire.MAX_OPS) {
                send(ops);
                ops.clear();
            }
        }
        Iterator<TrackedTrident> tridentIterator = tridents.values().iterator();
        while (tridentIterator.hasNext() && budget > 0) {
            TrackedTrident state = tridentIterator.next();
            if (now - state.lastCheck < CHECK_INTERVAL_NANOS) continue;
            state.lastCheck = now;
            budget--;
            Entity entity = Bukkit.getEntity(state.uuid);
            if (entity == null || !entity.isValid() || !(entity instanceof Trident trident)) {
                if (entity == null) { tridentIterator.remove(); state.variant = -1; }
                continue;
            }
            Map<String, Integer> selectors = tridentCatalog.selectors();
            int selected = selectorId(trident.getItemStack(), selectors);
            float yaw = state.yaw, elevation = state.elevation;
            if (selected > 0) {
                Vector velocity = trident.getVelocity();
                var location = trident.getLocation();
                TridentProjectileBridge.Direction fallback = new TridentProjectileBridge.Direction(
                        TridentProjectileBridge.wrap(-location.getYaw()),
                        Math.max(-90f, Math.min(90f, location.getPitch())));
                TridentProjectileBridge.Direction direction = trident.isInBlock()
                        ? fallback
                        : TridentProjectileBridge.direction(velocity.getX(), velocity.getY(), velocity.getZ(), fallback);
                yaw = direction.yaw();
                elevation = direction.elevation();
            }
            boolean changed = state.variant != selected || state.yaw != yaw || state.elevation != elevation;
            boolean refresh = ++state.ticks >= 20;
            if (changed || refresh) {
                state.variant = selected;
                state.yaw = yaw;
                state.elevation = elevation;
                state.ticks = 0;
                ops.add(new EntityWire.Trident(state.uuid, Math.max(0, selected), yaw, elevation));
            }
            if (ops.size() >= EntityWire.MAX_OPS) {
                send(ops);
                ops.clear();
            }
        }
        if (!ops.isEmpty()) send(ops);
    }

    private void send(List<EntityWire.Op> ops) {
        try {
            byte[] body = EntityWire.encode(ops);
            channel.sendEntityState(body);
        } catch (RuntimeException invalid) {
            plugin.getLogger().warning("Could not send proxy entity state: " + invalid.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private static int selectorId(ItemStack stack, Map<String, Integer> selectors) {
        if (stack == null || stack.getType() != org.bukkit.Material.TRIDENT || !stack.hasItemMeta()) return 0;
        var meta = stack.getItemMeta();
        String model = meta.hasItemModel() && meta.getItemModel() != null ? meta.getItemModel().toString() : null;
        Integer cmd = meta.hasCustomModelData() ? meta.getCustomModelData() : null;
        return TridentProjectileBridge.select(selectors, model, cmd);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        mobs.clear();
        tridents.clear();
    }
}
