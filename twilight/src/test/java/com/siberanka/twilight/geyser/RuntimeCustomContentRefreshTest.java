package com.siberanka.twilight.geyser;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeCustomContentRefreshTest {
    @Test
    void reportsWhenRuntimeRefreshCapabilityIsAbsent() {
        assertTrue(RuntimeCustomContentRefresh.request(new UpstreamApi()).isEmpty());
    }

    @Test
    void completesAfterRuntimeRefreshSucceeds() {
        var refresh = new CompletableFuture<Void>();
        var request = RuntimeCustomContentRefresh.request(new ForkApi(refresh)).orElseThrow();

        assertFalse(request.isDone());
        refresh.complete(null);
        assertDoesNotThrow(request::join);
    }

    @Test
    void preservesRuntimeRefreshFailure() {
        var failure = new IllegalStateException("catalog rebuild failed");
        var refresh = RuntimeCustomContentRefresh.request(new ForkApi(CompletableFuture.failedFuture(failure)))
                .orElseThrow();

        CompletionException thrown = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class, refresh::join);
        assertSame(failure, thrown.getCause());
    }

    @Test
    void invokesRefreshThroughPublicApiInterface() {
        var refresh = RuntimeCustomContentRefresh.request(new HiddenForkApi()).orElseThrow();

        assertDoesNotThrow(refresh::join);
    }

    @Test
    void scopedRequestIsUsedWhenTheGeyserExposesTheScopedOverload() {
        ScopedApi api = new ScopedApi();
        var request = RuntimeCustomContentRefresh.request(api, java.util.Set.of(RuntimeCustomContentRefresh.Scope.ENTITIES))
                .orElseThrow();
        assertDoesNotThrow(request::join);
        assertTrue(api.scopedCalled);
        assertFalse(api.fullCalled);
        assertEquals(java.util.Set.of(org.geysermc.geyser.api.util.CustomContentScope.ENTITIES), api.scopes);
    }

    @Test
    void scopedRequestFallsBackToFullRefreshOnABasicImplementation() {
        var refresh = new CompletableFuture<Void>();
        var api = new ForkApi(refresh);
        var request = RuntimeCustomContentRefresh.request(api, java.util.Set.of(RuntimeCustomContentRefresh.Scope.ITEMS))
                .orElseThrow();
        assertFalse(request.isDone());
        refresh.complete(null);
        assertDoesNotThrow(request::join);
    }

    @Test
    void allOrEmptyScopesUseTheFullRefresh() {
        ScopedApi api = new ScopedApi();
        RuntimeCustomContentRefresh.request(api, java.util.Set.of(RuntimeCustomContentRefresh.Scope.ALL)).orElseThrow().join();
        assertTrue(api.fullCalled);
        assertFalse(api.scopedCalled);
    }

    @Test
    void staleConnectionsOnlyIncludeTheStaleOnesWhenTheApiReportsThem() {
        TestApi api = new TestApi();
        api.stale.add(api.connections.get(1));
        var stale = RuntimeCustomContentRefresh.staleConnections(api);
        assertEquals(1, stale.size());
        assertSame(api.connections.get(1), stale.get(0));
        assertEquals(0, RuntimeCustomContentRefresh.staleConnections(new TestApi()).size(),
                "migrated connections are not stale");
        assertEquals(2, RuntimeCustomContentRefresh.staleConnections(new PlainOnlineApi()).size(),
                "without a stale check every online connection is reported");
    }

    @Test
    void disconnectsOnlineSessionsWhenTheRunningGeyserExposesThem() {
        TestApi api = new TestApi();
        assertEquals(2, RuntimeCustomContentRefresh.disconnectOnline(api, "reconnect"));
        assertEquals(java.util.List.of("reconnect", "reconnect"), api.reasons);
        assertEquals(0, RuntimeCustomContentRefresh.disconnectOnline(new UpstreamApi(), "reconnect"));
    }

    public static final class ScopedApi {
        boolean scopedCalled, fullCalled;
        java.util.Set<org.geysermc.geyser.api.util.CustomContentScope> scopes = java.util.Set.of();

        public CompletableFuture<Void> refreshCustomContent() {
            fullCalled = true;
            return CompletableFuture.completedFuture(null);
        }

        public CompletableFuture<Void> refreshCustomContent(java.util.Set<org.geysermc.geyser.api.util.CustomContentScope> scopes) {
            scopedCalled = true;
            this.scopes = java.util.Set.copyOf(scopes);
            return CompletableFuture.completedFuture(null);
        }
    }

    public static final class TestApi {
        final java.util.List<String> reasons = new java.util.ArrayList<>();
        final java.util.List<TestConnection> connections = java.util.List.of(
                new TestConnection(reasons), new TestConnection(reasons));
        final java.util.Set<TestConnection> stale = new java.util.HashSet<>();

        public java.util.Collection<TestConnection> onlineConnections() {
            return connections;
        }

        public boolean customContentStale(TestConnection connection) {
            return stale.contains(connection);
        }
    }

    public static final class TestConnection {
        private final java.util.List<String> reasons;

        TestConnection(java.util.List<String> reasons) {
            this.reasons = reasons;
        }

        public void disconnect(String reason) {
            reasons.add(reason);
        }
    }

    public static final class PlainOnlineApi {
        public java.util.Collection<Object> onlineConnections() {
            return java.util.List.of(new Object(), new Object());
        }
    }

    public static final class UpstreamApi {
    }

    public interface ForkApiContract {
        CompletableFuture<Void> refreshCustomContent();
    }

    public static final class ForkApi {
        private final CompletableFuture<Void> refresh;

        public ForkApi(CompletableFuture<Void> refresh) {
            this.refresh = refresh;
        }

        public CompletableFuture<Void> refreshCustomContent() {
            return refresh;
        }
    }

    private static final class HiddenForkApi implements ForkApiContract {
        @Override
        public CompletableFuture<Void> refreshCustomContent() {
            return CompletableFuture.completedFuture(null);
        }
    }
}
