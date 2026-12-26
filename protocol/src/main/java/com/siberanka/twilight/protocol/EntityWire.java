/*
 * Copyright (c) 2026 siberanka.
 * Licensed under the Twilight License (PolyForm Noncommercial 1.0.0 with additional terms); see LICENSE.
 */
package com.siberanka.twilight.protocol;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Compact wire format for entity property and custom trident projectile state sent from a backend
 * server to twilight-proxy over the signed {@link PackChannel#ENTITY_STATE} message.
 */
public final class EntityWire {
    public static final byte PROPERTY = 1;
    public static final byte TRIDENT = 2;
    public static final byte REMOVE = 3;
    public static final int MAX_OPS = 128;
    private static final int MAX_STRING = 96;

    public sealed interface Op permits Property, Trident, Remove {}

    /** Sets a custom entity property on the entity with this UUID. */
    public record Property(UUID entity, String bedrock, String property, int value) implements Op {}

    /** Selects a custom trident actor variant (1-256, 0 restores the native projectile) and orientation. */
    public record Trident(UUID entity, int variant, float yaw, float elevation) implements Op {}

    /** The entity left the world: the proxy forgets its stored state. */
    public record Remove(UUID entity) implements Op {}

    private EntityWire() {
    }

    public static byte[] encode(List<Op> ops) {
        if (ops == null || ops.isEmpty() || ops.size() > MAX_OPS) throw new IllegalArgumentException("operation count");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(ops.size());
            for (Op op : ops) {
                if (op instanceof Property property) {
                    out.writeByte(PROPERTY);
                    writeUuid(out, property.entity());
                    writeString(out, property.bedrock());
                    writeString(out, property.property());
                    out.writeInt(property.value());
                } else if (op instanceof Trident trident) {
                    out.writeByte(TRIDENT);
                    writeUuid(out, trident.entity());
                    out.writeInt(trident.variant());
                    out.writeFloat(trident.yaw());
                    out.writeFloat(trident.elevation());
                } else if (op instanceof Remove remove) {
                    out.writeByte(REMOVE);
                    writeUuid(out, remove.entity());
                } else {
                    throw new IllegalArgumentException("unknown operation");
                }
            }
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public static List<Op> decode(byte[] body) {
        if (body == null || body.length == 0) throw new IllegalArgumentException("empty body");
        ByteBuffer in = ByteBuffer.wrap(body);
        int count = Byte.toUnsignedInt(in.get());
        if (count == 0 || count > MAX_OPS) throw new IllegalArgumentException("operation count");
        List<Op> ops = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (in.remaining() < 1) throw new IllegalArgumentException("truncated operation");
            byte type = in.get();
            switch (type) {
                case PROPERTY -> {
                    UUID entity = readUuid(in);
                    String bedrock = readString(in);
                    String property = readString(in);
                    require(in, 4);
                    int value = in.getInt();
                    if (!validIdentifier(bedrock) || !validIdentifier(property)) throw new IllegalArgumentException("identifier");
                    ops.add(new Property(entity, bedrock, property, value));
                }
                case TRIDENT -> {
                    UUID entity = readUuid(in);
                    require(in, 4 + 4 + 4);
                    int variant = in.getInt();
                    float yaw = in.getFloat();
                    float elevation = in.getFloat();
                    if (variant < 0 || variant > 256 || !Float.isFinite(yaw) || !Float.isFinite(elevation)) {
                        throw new IllegalArgumentException("trident state");
                    }
                    ops.add(new Trident(entity, variant, yaw, elevation));
                }
                case REMOVE -> ops.add(new Remove(readUuid(in)));
                default -> throw new IllegalArgumentException("unknown operation " + type);
            }
        }
        if (in.remaining() != 0) throw new IllegalArgumentException("trailing bytes");
        return List.copyOf(ops);
    }

    private static void writeUuid(DataOutputStream out, UUID uuid) throws IOException {
        if (uuid == null) throw new IllegalArgumentException("uuid");
        out.writeLong(uuid.getMostSignificantBits());
        out.writeLong(uuid.getLeastSignificantBits());
    }

    private static UUID readUuid(ByteBuffer in) {
        require(in, 16);
        return new UUID(in.getLong(), in.getLong());
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        if (!validIdentifier(value)) throw new IllegalArgumentException("identifier");
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        out.writeByte(bytes.length);
        out.write(bytes);

    }

    private static String readString(ByteBuffer in) {
        require(in, 1);
        int length = Byte.toUnsignedInt(in.get());
        if (length == 0 || length > MAX_STRING) throw new IllegalArgumentException("string length");
        require(in, length);
        byte[] bytes = new byte[length];
        in.get(bytes);
        String value = new String(bytes, StandardCharsets.US_ASCII);
        if (!validIdentifier(value)) throw new IllegalArgumentException("identifier");
        return value;
    }

    private static boolean validIdentifier(String value) {
        return value != null && value.matches("[a-z0-9_.-]{1,64}:[a-z0-9_./-]{1,64}");
    }

    private static void require(ByteBuffer in, int bytes) {
        if (in.remaining() < bytes) throw new IllegalArgumentException("truncated");
    }
}
