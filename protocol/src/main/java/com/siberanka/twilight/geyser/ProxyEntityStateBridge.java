/*
 * Copyright (c) 2026 siberanka.
 * Licensed under the Twilight License (PolyForm Noncommercial 1.0.0 with additional terms); see LICENSE.
 */
package com.siberanka.twilight.geyser;

import com.google.gson.JsonObject;
import com.siberanka.twilight.protocol.EntityWire;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.entity.definition.GeyserEntityDefinition;
import org.geysermc.geyser.api.entity.property.GeyserEntityProperty;
import org.geysermc.geyser.api.entity.property.type.GeyserIntEntityProperty;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.java.ServerSpawnEntityEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineEntitiesEvent;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineEntityPropertiesEvent;
import org.geysermc.geyser.api.util.Identifier;
import org.geysermc.geyser.entity.BedrockEntityDefinition;
import org.geysermc.geyser.entity.type.Entity;
import org.geysermc.geyser.session.GeyserSession;
import org.cloudburstmc.protocol.bedrock.data.entity.FloatEntityProperty;
import org.cloudburstmc.protocol.bedrock.packet.RemoveEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityDataPacket;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipFile;

/**
 * Proxy half of native mob skins and custom trident projectiles: registers the catalog properties and
 * projectile actors with the proxy's Geyser and applies the per-entity state a backend sends over the
 * signed plugin channel ({@code ENTITY_STATE}) to each Bedrock session on that backend.
 */
public final class ProxyEntityStateBridge implements AutoCloseable {
    private static final String MOB_CATALOG = "twilight/mob_skins.json";
    private static final String TRIDENT_CATALOG = "twilight/trident-projectiles.json";
    private static final String YAW = "twilight:flight_yaw";
    private static final String ELEVATION = "twilight:flight_elevation";

    private record MobProperty(String bedrock, String property) {}
    private record Catalogs(Map<String, MobProperty> mobs, Map<String, Integer> tridentSelectors, int maxActor) {
        static final Catalogs EMPTY = new Catalogs(Map.of(), Map.of(), 0);
    }

    private final Logger logger;
    private final Supplier<Collection<Path>> packs;
    private final Function<GeyserSession, String> scope;
    private final EventRegistrar registrar;
    private final Map<String, MobProperty> mobPropertiesByChannel = new ConcurrentHashMap<>();
    private final Map<String, Identifier> mobPropertyIdByChannel = new ConcurrentHashMap<>();
    private final Map<String, GeyserIntEntityProperty> mobHandles = new ConcurrentHashMap<>();
    private final Map<Integer, BedrockEntityDefinition> actors = new ConcurrentHashMap<>();
    private final Map<Integer, Float> yawIndex = new ConcurrentHashMap<>(), elevationIndex = new ConcurrentHashMap<>();
    private final Map<String, Map<UUID, List<EntityWire.Property>>> properties = new ConcurrentHashMap<>();
    private final Map<String, Map<UUID, EntityWire.Trident>> tridents = new ConcurrentHashMap<>();
    private final Map<GeyserSession, Map<UUID, BedrockEntityDefinition>> swapped = new ConcurrentHashMap<>();
    private volatile Catalogs catalogs = Catalogs.EMPTY;
    private volatile boolean closed;

    private ProxyEntityStateBridge(Object owner, Supplier<Collection<Path>> packs, Function<GeyserSession, String> scope, Logger logger) {
        this.registrar = EventRegistrar.of(owner);
        this.packs = packs;
        this.scope = scope;
        this.logger = logger;
    }

    /** Starts the bridge; {@code scope} maps a Bedrock session to the backend server name it plays on. */
    public static ProxyEntityStateBridge create(Object owner, Supplier<Collection<Path>> packs,
                                                Function<GeyserSession, String> scope, Logger logger) {
        ProxyEntityStateBridge bridge = new ProxyEntityStateBridge(owner, packs, scope, logger);
        GeyserEvents.subscribe(bridge.registrar, GeyserDefineEntitiesEvent.class, bridge::defineEntities);
        GeyserEvents.subscribe(bridge.registrar, GeyserDefineEntityPropertiesEvent.class, bridge::defineProperties);
        GeyserEvents.subscribe(bridge.registrar, ServerSpawnEntityEvent.class, bridge::spawn);
        bridge.catalogs = readCatalogs(packs.get());
        return bridge;
    }

    private void defineEntities(GeyserDefineEntitiesEvent event) {
        catalogs = readCatalogs(packs.get());
        actors.clear();
        Map<String, MobProperty> channels = new LinkedHashMap<>();
        catalogs.mobs().forEach((channel, property) -> channels.put(channel, property));
        mobPropertiesByChannel.clear();
        mobPropertiesByChannel.putAll(channels);
        for (int id = 1; id <= catalogs.maxActor(); id++) {
            try {
                var definition = org.geysermc.geyser.api.entity.custom.CustomEntityDefinition.of(
                        Identifier.of("twilight:trident_projectile_" + id));
                event.register(definition);
                actors.put(id, (BedrockEntityDefinition) definition);
            } catch (RuntimeException | LinkageError failure) {
                log("Custom trident projectile actor " + id + " could not be defined: " + failure.getMessage());
            }
        }
    }

    private void defineProperties(GeyserDefineEntityPropertiesEvent event) {
        if (mobPropertiesByChannel.isEmpty() && catalogs.mobs().isEmpty()) {
            catalogs = readCatalogs(packs.get());
            mobPropertiesByChannel.putAll(catalogs.mobs());
        }
        mobHandles.clear();
        for (var entry : mobPropertiesByChannel.entrySet()) {
            MobProperty property = entry.getValue();
            try {
                GeyserIntEntityProperty handle = event.registerIntegerProperty(Identifier.of(property.bedrock()),
                        Identifier.of(property.property()), 0, 32767, 0);
                mobHandles.put(property.bedrock() + "|" + property.property(), handle);
                mobPropertyIdByChannel.put(entry.getKey(), Identifier.of(property.property()));
            } catch (RuntimeException | LinkageError failure) {
                log("Mob skin property " + property.bedrock() + "/" + property.property() + " was rejected: " + failure.getMessage());
            }
        }
        yawIndex.clear();
        elevationIndex.clear();
        for (Integer id : actors.keySet()) {
            Identifier actor = Identifier.of("twilight:trident_projectile_" + id);
            try {
                var yaw = event.registerFloatProperty(actor, Identifier.of(YAW), -180f, 180f, 0f);
                var elevation = event.registerFloatProperty(actor, Identifier.of(ELEVATION), -90f, 90f, 0f);
                BedrockEntityDefinition definition = actors.get(id);
                if (definition != null) {
                    yawIndex.put(id, (float) definition.registeredProperties().getPropertyIndex(YAW));
                    elevationIndex.put(id, (float) definition.registeredProperties().getPropertyIndex(ELEVATION));
                }
            } catch (RuntimeException | LinkageError failure) {
                log("Trident projectile orientation properties were rejected: " + failure.getMessage());
            }
        }
    }

    private void spawn(ServerSpawnEntityEvent event) {
        if (closed) return;
        final GeyserSession session;
        try {
            if (!(event.connection() instanceof GeyserSession found)) return;
            session = found;
        } catch (RuntimeException | LinkageError unavailable) {
            return;
        }
        String server = scopeOf(session);
        if (server == null) return;
        UUID uuid = event.uuid();
        Map<UUID, EntityWire.Trident> tridentState = tridents.get(server);
        EntityWire.Trident trident = tridentState == null ? null : tridentState.get(uuid);
        if (trident != null && trident.variant() > 0) {
            BedrockEntityDefinition actor = actors.get(trident.variant());
            if (actor != null) {
                BedrockEntityDefinition original = event.definition() instanceof BedrockEntityDefinition definition
                        ? definition : null;
                event.definition(actor);
                if (original != null && original != actor) {
                    swapped.computeIfAbsent(session, ignored -> new ConcurrentHashMap<>())
                            .putIfAbsent(uuid, original);
                }
            }
        }
        Map<UUID, List<EntityWire.Property>> propertyState = properties.get(server);
        List<EntityWire.Property> values = propertyState == null ? List.of() : propertyState.get(uuid);
        if ((values != null && !values.isEmpty()) || trident != null) {
            event.preSpawnConsumer(spawned -> {
                if (closed || !(spawned instanceof Entity entity)) return;
                try {
                    applyOnEntity(entity, trident);
                    if (values != null) for (EntityWire.Property value : values) applyProperty(entity, value);
                } catch (RuntimeException | LinkageError failure) {
                    log("Could not apply proxy entity state to a spawned entity: " + failure.getMessage());
                }
            });
        }
    }

    /** Applies an {@code ENTITY_STATE} body from a backend to stored state and connected sessions. */
    public void onState(String server, byte[] body) {
        if (closed || server == null) return;
        final List<EntityWire.Op> ops;
        try {
            ops = EntityWire.decode(body);
        } catch (RuntimeException invalid) {
            log("Ignored an invalid entity state message from " + server + ": " + invalid.getMessage());
            return;
        }
        for (EntityWire.Op op : ops) {
            if (op instanceof EntityWire.Property property) {
                properties.computeIfAbsent(server, ignored -> new ConcurrentHashMap<>())
                        .computeIfAbsent(property.entity(), ignored -> new java.util.concurrent.CopyOnWriteArrayList<>())
                        .removeIf(existing -> existing.bedrock().equals(property.bedrock())
                                && existing.property().equals(property.property()));
                properties.get(server).get(property.entity()).add(property);
            } else if (op instanceof EntityWire.Trident trident) {
                tridents.computeIfAbsent(server, ignored -> new ConcurrentHashMap<>()).put(trident.entity(), trident);
            } else if (op instanceof EntityWire.Remove remove) {
                Map<UUID, List<EntityWire.Property>> values = properties.get(server);
                if (values != null) values.remove(remove.entity());
                Map<UUID, EntityWire.Trident> projectiles = tridents.get(server);
                if (projectiles != null) projectiles.remove(remove.entity());
            }
        }
        applyToSessions(server, ops);
    }

    private void applyToSessions(String server, List<EntityWire.Op> ops) {
        Collection<?> online;
        try {
            online = GeyserApi.api().onlineConnections();
        } catch (RuntimeException | LinkageError unavailable) {
            return;
        }
        for (Object connection : List.copyOf(online)) {
            if (!(connection instanceof GeyserSession session) || session.isClosed()) continue;
            if (!server.equals(scopeOf(session))) continue;
            try {
                session.executeInEventLoop(() -> {
                    if (closed || session.isClosed()) return;
                    for (EntityWire.Op op : ops) {
                        try {
                            if (op instanceof EntityWire.Property property) {
                                Entity entity = session.getEntityCache().getEntityByUuid(property.entity());
                                if (entity != null) applyProperty(entity, property);
                            } else if (op instanceof EntityWire.Trident trident) {
                                applyTrident(session, trident);
                            } else if (op instanceof EntityWire.Remove remove) {
                                restoreDefinition(session, remove.entity());
                            }
                        } catch (RuntimeException | LinkageError failure) {
                            log("Could not apply entity state to a Bedrock session: " + failure.getMessage());
                        }
                    }
                });
            } catch (RuntimeException | LinkageError unavailable) {
                // Session loop unavailable; the next state update or reconnect covers it.
            }
        }
    }

    private String scopeOf(GeyserSession session) {
        try {
            return scope.apply(session);
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private void applyOnEntity(org.geysermc.geyser.api.entity.type.GeyserEntity entity, EntityWire.Trident trident) {
        if (trident == null || !(entity instanceof Entity internal)) return;
        if (trident.variant() > 0) sendOrientation(internal, trident);
    }

    private void applyProperty(Entity entity, EntityWire.Property property) {
        GeyserIntEntityProperty handle = mobHandles.get(property.bedrock() + "|" + property.property());
        if (handle == null) return;
        String actual = entity.bedrockDefinition() == null ? "" : entity.bedrockDefinition().identifier().toString();
        if (!actual.equals(property.bedrock())) return;
        entity.updateProperty(handle, property.value());
        entity.updateBedrockMetadata();
    }

    private void applyTrident(GeyserSession session, EntityWire.Trident state) {
        Entity entity = session.getEntityCache().getEntityByUuid(state.entity());
        if (entity == null || !entity.isValid()) return;
        Map<UUID, BedrockEntityDefinition> originals = swapped.computeIfAbsent(session, ignored -> new ConcurrentHashMap<>());
        BedrockEntityDefinition current = entity.bedrockDefinition();
        if (state.variant() <= 0) {
            restoreDefinition(session, state.entity());
            return;
        }
        BedrockEntityDefinition actor = actors.get(state.variant());
        if (actor == null || current == actor) {
            if (current == actor) sendOrientation(entity, state);
            return;
        }
        if (actor.registeredProperties().getPropertyIndex(YAW) < 0
                || actor.registeredProperties().getPropertyIndex(ELEVATION) < 0) return;
        if (current != null) originals.putIfAbsent(state.entity(), current);
        RemoveEntityPacket remove = new RemoveEntityPacket();
        remove.setUniqueEntityId(entity.geyserId());
        session.sendUpstreamPacket(remove);
        try {
            entity.bedrockDefinition(actor);
            entity.getMetadata().put(org.cloudburstmc.protocol.bedrock.data.entity.EntityDataTypes.WIDTH, entity.getBoundingBoxWidth());
            entity.getMetadata().put(org.cloudburstmc.protocol.bedrock.data.entity.EntityDataTypes.HEIGHT, entity.getBoundingBoxHeight());
            entity.spawnEntity();
        } catch (RuntimeException | LinkageError failure) {
            if (current != null) entity.bedrockDefinition(current);
            entity.spawnEntity();
            throw failure;
        }
        sendOrientation(entity, state);
    }

    private void restoreDefinition(GeyserSession session, UUID uuid) {
        Map<UUID, BedrockEntityDefinition> originals = swapped.get(session);
        if (originals == null) return;
        BedrockEntityDefinition original = originals.remove(uuid);
        if (original == null) return;
        Entity entity = session.getEntityCache().getEntityByUuid(uuid);
        if (entity == null || !entity.isValid()) return;
        RemoveEntityPacket remove = new RemoveEntityPacket();
        remove.setUniqueEntityId(entity.geyserId());
        session.sendUpstreamPacket(remove);
        entity.bedrockDefinition(original);
        entity.spawnEntity();
    }

    private void sendOrientation(Entity entity, EntityWire.Trident state) {
        BedrockEntityDefinition actor = entity.bedrockDefinition();
        if (actor == null) return;
        int yaw = actor.registeredProperties().getPropertyIndex(YAW);
        int elevation = actor.registeredProperties().getPropertyIndex(ELEVATION);
        if (yaw < 0 || elevation < 0) return;
        SetEntityDataPacket packet = new SetEntityDataPacket();
        packet.setRuntimeEntityId(entity.geyserId());
        packet.getProperties().getFloatProperties().add(new FloatEntityProperty(yaw, state.yaw()));
        packet.getProperties().getFloatProperties().add(new FloatEntityProperty(elevation, state.elevation()));
        var session = entity.getSession();
        if (session != null) session.sendUpstreamPacket(packet);
    }

    private static Catalogs readCatalogs(Collection<Path> packs) {
        Map<String, MobProperty> mobs = new LinkedHashMap<>();
        Map<String, Integer> selectors = new LinkedHashMap<>();
        int maxActor = 0;
        for (Path pack : packs == null ? List.<Path>of() : packs) {
            if (pack == null || !Files.isRegularFile(pack)) continue;
            try (ZipFile zip = new ZipFile(pack.toFile())) {
                JsonObject mobCatalog = PackCatalogJson.read(zip, MOB_CATALOG, 2 * 1024 * 1024);
                if (mobCatalog != null && mobCatalog.has("format") && mobCatalog.get("format").getAsInt() == 1
                        && mobCatalog.has("mobs")) {
                    for (var entry : mobCatalog.getAsJsonObject("mobs").entrySet()) {
                        if (mobs.size() >= 32) break;
                        JsonObject mob = entry.getValue().getAsJsonObject();
                        if (!entry.getKey().matches("minecraft:[a-z_]{1,64}(#(biome|level))?") || !mob.has("bedrock")) continue;
                        String bedrock = mob.get("bedrock").getAsString();
                        String property = mob.has("property") ? mob.get("property").getAsString() : "twilight:mob_skin";
                        if (!bedrock.matches("minecraft:[a-z0-9_]{1,64}")) continue;
                        if (!property.equals("twilight:mob_skin") && !property.equals("twilight:mob_skin_level")) continue;
                        mobs.putIfAbsent(entry.getKey(), new MobProperty(bedrock, property));
                    }
                }
                JsonObject tridentCatalog = PackCatalogJson.read(zip, TRIDENT_CATALOG, 64 * 1024);
                if (tridentCatalog != null && tridentCatalog.has("selectors")) {
                    for (var entry : tridentCatalog.getAsJsonObject("selectors").entrySet()) {
                        int id = entry.getValue().getAsInt();
                        if (id <= 0 || id > 256) continue;
                        selectors.putIfAbsent(entry.getKey(), id);
                        maxActor = Math.max(maxActor, id);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // A pack being replaced or without these catalogs simply contributes none.
            }
        }
        return new Catalogs(Map.copyOf(mobs), Map.copyOf(selectors), maxActor);
    }

    private void log(String message) {
        if (logger != null) logger.log(Level.WARNING, message);
    }

    /** The catalogs currently known, for diagnostics. */
    public String describe() {
        return "mob skin properties: " + mobPropertiesByChannel.size() + ", trident actors: " + actors.size();
    }

    @Override
    public void close() {
        closed = true;
        GeyserEvents.unregisterAll(registrar);
        properties.clear();
        tridents.clear();
        swapped.clear();
        mobHandles.clear();
    }
}
