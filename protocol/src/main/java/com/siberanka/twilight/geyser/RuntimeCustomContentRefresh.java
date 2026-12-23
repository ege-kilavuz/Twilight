/*
 * Copyright (c) 2026 siberanka.
 * Licensed under the Twilight License (PolyForm Noncommercial 1.0.0 with additional terms); see LICENSE.
 */
package com.siberanka.twilight.geyser;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Optional runtime capability exposed by Twilight-compatible Geyser forks. */
public final class RuntimeCustomContentRefresh {
    /**
     * The part of the custom content that changed and must be rebuilt. Names match Geyser's
     * {@code org.geysermc.geyser.api.util.CustomContentScope}; the API is reached reflectively so
     * Twilight does not depend on the fork-only classes.
     */
    public enum Scope {
        RESOURCE_PACKS, SKULLS, BLOCKS, ITEMS, ENTITIES, ALL
    }

    private static final String SCOPE_ENUM = "org.geysermc.geyser.api.util.CustomContentScope";

    private RuntimeCustomContentRefresh() {
    }

    /**
     * Requests a runtime custom-content refresh when the API exposes it. An empty result means the running Geyser
     * does not support the capability; a present future completes only after Geyser publishes the refreshed content.
     */
    public static Optional<CompletableFuture<Void>> request(Object api) {
        return request(api, Set.of(Scope.ALL));
    }

    /**
     * Requests a scoped refresh when the API supports it, falling back to the full no-argument refresh on a
     * Geyser that only has the basic capability. An empty set or {@link Scope#ALL} asks for everything.
     */
    public static Optional<CompletableFuture<Void>> request(Object api, Set<Scope> scopes) {
        if (api == null) return Optional.empty();
        Set<Scope> requested = scopes == null || scopes.isEmpty() ? Set.of(Scope.ALL) : Set.copyOf(scopes);
        if (!requested.contains(Scope.ALL)) {
            Method scoped = scopedMethod(api.getClass());
            if (scoped != null) {
                Object values = scopeValues(api.getClass().getClassLoader(), requested);
                if (values != null) {
                    return invoke(api, scoped, values);
                }
            }
        }
        final Method method;
        try {
            method = api.getClass().getMethod("refreshCustomContent");
            if (!Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                Method contract = publicContract(api.getClass());
                if (contract != null) {
                    return invoke(api, contract);
                }
            }
        } catch (NoSuchMethodException absent) {
            return Optional.empty();
        } catch (SecurityException failure) {
            return Optional.of(CompletableFuture.failedFuture(failure));
        }

        return invoke(api, method);
    }

    private static Method scopedMethod(Class<?> type) {
        try {
            Method method = type.getMethod("refreshCustomContent", Set.class);
            if (Modifier.isPublic(method.getDeclaringClass().getModifiers())) return method;
        } catch (NoSuchMethodException | SecurityException ignored) {
            // Older or minimal implementations only expose the no-argument refresh.
        }
        for (Class<?> contract : type.getInterfaces()) {
            Method inherited = scopedMethod(contract);
            if (inherited != null) return inherited;
        }
        Class<?> parent = type.getSuperclass();
        return parent == null ? null : scopedMethod(parent);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object scopeValues(ClassLoader loader, Set<Scope> scopes) {
        try {
            Class<?> enumType = Class.forName(SCOPE_ENUM, false, loader == null ? RuntimeCustomContentRefresh.class.getClassLoader() : loader);
            if (!enumType.isEnum()) return null;
            Set<Object> values = new LinkedHashSet<>();
            for (Scope scope : scopes) {
                values.add(Enum.valueOf((Class<? extends Enum>) enumType, scope.name()));
            }
            return values;
        } catch (ClassNotFoundException | IllegalArgumentException | LinkageError unavailable) {
            return null;
        }
    }

    private static Optional<CompletableFuture<Void>> invoke(Object api, Method method, Object... arguments) {
        try {
            Object result = method.invoke(api, arguments);
            if (result instanceof CompletableFuture<?> future) {
                return Optional.of(future.thenApply(ignored -> (Void) null));
            }
            return Optional.of(CompletableFuture.failedFuture(new IllegalStateException(
                    "Geyser refreshCustomContent() did not return a CompletableFuture")));
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            return Optional.of(CompletableFuture.failedFuture(cause));
        } catch (ReflectiveOperationException failure) {
            return Optional.of(CompletableFuture.failedFuture(failure));
        }
    }

    /** The Bedrock connections currently online in Geyser, if the running Geyser exposes them. */
    public static List<Object> onlineConnections(Object api) {
        if (api == null) return List.of();
        final Object connections;
        try {
            connections = api.getClass().getMethod("onlineConnections").invoke(api);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return List.of();
        }
        if (!(connections instanceof Collection<?> online)) return List.of();
        return List.copyOf(online);
    }

    /**
     * The online Bedrock connections that still pin a generation that cannot be migrated to the
     * published one. When the running Geyser does not expose the stale check, every online connection
     * is reported so callers keep their reconnect behaviour.
     */
    public static List<Object> staleConnections(Object api) {
        List<Object> online = onlineConnections(api);
        if (online.isEmpty()) return online;
        Method stale = staleMethod(api.getClass());
        if (stale == null) return online;
        List<Object> result = new ArrayList<>();
        for (Object connection : online) {
            try {
                if (Boolean.TRUE.equals(stale.invoke(api, connection))) result.add(connection);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                result.add(connection);
            }
        }
        return result;
    }

    /**
     * Whether the connection still pins a generation that the published content cannot migrate in place.
     * A Geyser that has no such check (official builds) reports every connection as stale, so callers keep
     * their usual reconnect behaviour.
     */
    public static boolean isStale(Object api, Object connection) {
        if (api == null || connection == null) return true;
        Method stale = staleMethod(api.getClass());
        if (stale == null) return true;
        try {
            return Boolean.TRUE.equals(stale.invoke(api, connection));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return true;
        }
    }

    private static Method staleMethod(Class<?> type) {
        try {
            for (Method method : type.getMethods()) {
                if (method.getName().equals("customContentStale") && method.getParameterCount() == 1
                        && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                    return method;
                }
            }
            if (type.getSuperclass() != null) return staleMethod(type.getSuperclass());
        } catch (SecurityException ignored) {
            // Fall through to the conservative behaviour.
        }
        return null;
    }

    /** Sends a chat message to a Geyser connection when it supports messages. */
    public static boolean sendMessage(Object connection, String message) {
        if (connection == null) return false;
        try {
            connection.getClass().getMethod("sendMessage", String.class).invoke(connection, message);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            return false;
        }
    }

    /**
     * Disconnects the given Bedrock sessions, when the running Geyser exposes the disconnect method.
     * Returns the number of sessions asked to leave.
     */
    public static int disconnectConnections(Collection<?> connections, String reason) {
        if (connections == null) return 0;
        int disconnected = 0;
        for (Object connection : List.copyOf(connections)) {
            if (disconnect(connection, reason)) disconnected++;
        }
        return disconnected;
    }

    /**
     * Disconnects the Bedrock sessions currently connected through Geyser, when the running Geyser exposes
     * its online connections and the disconnect method. Existing sessions keep their old generation; they
     * receive the published content again when they reconnect. Returns the number of sessions asked to leave.
     */
    public static int disconnectOnline(Object api, String reason) {
        return disconnectConnections(onlineConnections(api), reason);
    }

    private static boolean disconnect(Object connection, String reason) {
        if (connection == null) return false;
        try {
            connection.getClass().getMethod("disconnect", String.class).invoke(connection, reason);
            return true;
        } catch (NoSuchMethodException missingStringDisconnect) {
            try {
                connection.getClass().getMethod("disconnect").invoke(connection);
                return true;
            } catch (ReflectiveOperationException | RuntimeException failure) {
                return false;
            }
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return false;
        }
    }

    private static Method publicContract(Class<?> type) {
        for (Class<?> contract : type.getInterfaces()) {
            if (Modifier.isPublic(contract.getModifiers())) {
                try {
                    Method method = contract.getMethod("refreshCustomContent");
                    if (Modifier.isPublic(method.getDeclaringClass().getModifiers())) return method;
                } catch (NoSuchMethodException ignored) {
                    // Search parent interfaces and the remaining contracts.
                }
            }
            Method inherited = publicContract(contract);
            if (inherited != null) return inherited;
        }
        Class<?> parent = type.getSuperclass();
        return parent == null ? null : publicContract(parent);
    }
}
