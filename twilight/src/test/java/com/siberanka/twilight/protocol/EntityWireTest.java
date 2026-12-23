package com.siberanka.twilight.protocol;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EntityWireTest {
    @Test
    void roundTripsPropertyTridentAndRemoveOperations() {
        UUID mob = UUID.randomUUID(), trident = UUID.randomUUID(), removed = UUID.randomUUID();
        List<EntityWire.Op> ops = List.of(
                new EntityWire.Property(mob, "minecraft:cow", "twilight:mob_skin", 7),
                new EntityWire.Trident(trident, 2, 45.5f, -12.25f),
                new EntityWire.Remove(removed));

        byte[] encoded = EntityWire.encode(ops);
        List<EntityWire.Op> decoded = EntityWire.decode(encoded);

        assertEquals(ops, decoded);
        assertEquals(7, assertInstanceOf(EntityWire.Property.class, decoded.get(0)).value());
        assertEquals(2, assertInstanceOf(EntityWire.Trident.class, decoded.get(1)).variant());
    }

    @Test
    void rejectsInvalidOrCorruptedBodies() {
        assertThrows(IllegalArgumentException.class, () -> EntityWire.decode(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> EntityWire.decode(new byte[]{1, 99}));
        assertThrows(IllegalArgumentException.class,
                () -> EntityWire.encode(List.of(new EntityWire.Property(UUID.randomUUID(), "Not An Id", "twilight:mob_skin", 1))));
        byte[] valid = EntityWire.encode(List.of(new EntityWire.Remove(UUID.randomUUID())));
        byte[] trailing = java.util.Arrays.copyOf(valid, valid.length + 1);
        assertThrows(IllegalArgumentException.class, () -> EntityWire.decode(trailing));
        byte[] truncated = java.util.Arrays.copyOf(valid, valid.length - 3);
        assertThrows(IllegalArgumentException.class, () -> EntityWire.decode(truncated));
    }

    @Test
    void signedChannelMessageCarriesEntityState() {
        PackChannel.Key key = PackChannel.Key.derive("0123456789abcdef0123456789abcdef");
        byte[] body = EntityWire.encode(List.of(new EntityWire.Property(UUID.randomUUID(), "minecraft:pig", "twilight:mob_skin", 3)));
        long now = 1_700_000_000_000L;
        byte[] message = PackChannel.entityState(key, now, body);

        Object decoded = PackChannel.read(message, List.of(key), now);
        assertInstanceOf(PackChannel.EntityState.class, decoded);
        assertEquals(List.of(new EntityWire.Property(
                        assertInstanceOf(EntityWire.Property.class, EntityWire.decode(body).get(0)).entity(),
                        "minecraft:pig", "twilight:mob_skin", 3)),
                EntityWire.decode(((PackChannel.EntityState) decoded).body()));
        assertFalse(PackChannel.read(message, List.of(key), now + PackChannel.MAX_AGE_MILLIS + 1) != null);
    }
}
