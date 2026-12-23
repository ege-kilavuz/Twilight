/*
 * Copyright (c) 2026 siberanka.
 * Licensed under the Twilight License (PolyForm Noncommercial 1.0.0 with additional terms); see LICENSE.
 */
package com.siberanka.twilight.geyser;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Optional runtime capability exposed by Twilight-compatible Geyser forks. */
public final class RuntimeCustomContentRefresh {
    private RuntimeCustomContentRefresh() {
    }

    /**
     * Requests a runtime custom-content refresh when the API exposes it. An empty result means the running Geyser
     * does not support the capability; a present future completes only after Geyser publishes the refreshed content.
     */
    public static Optional<CompletableFuture<Void>> request(Object api) {
        if (api == null) return Optional.empty();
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

    private static Optional<CompletableFuture<Void>> invoke(Object api, Method method) {
        try {
            Object result = method.invoke(api);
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

    /**
     * Disconnects the Bedrock sessions currently connected through Geyser, when the running Geyser exposes
     * its online connections and the disconnect method. Existing sessions keep their old generation; they
     * receive the published content again when they reconnect. Returns the number of sessions asked to leave.
     */
    public static int disconnectOnline(Object api, String reason) {
        if (api == null) return 0;
        final Object connections;
        try {
            connections = api.getClass().getMethod("onlineConnections").invoke(api);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return 0;
        }
        if (!(connections instanceof java.util.Collection<?> online)) return 0;
        int disconnected = 0;
        for (Object connection : java.util.List.copyOf(online)) {
            if (disconnect(connection, reason)) disconnected++;
        }
        return disconnected;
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
