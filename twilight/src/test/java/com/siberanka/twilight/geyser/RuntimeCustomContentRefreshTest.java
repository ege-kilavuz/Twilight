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
    void disconnectsOnlineSessionsWhenTheRunningGeyserExposesThem() {
        TestApi api = new TestApi();
        assertEquals(2, RuntimeCustomContentRefresh.disconnectOnline(api, "reconnect"));
        assertEquals(java.util.List.of("reconnect", "reconnect"), api.reasons);
        assertEquals(0, RuntimeCustomContentRefresh.disconnectOnline(new UpstreamApi(), "reconnect"));
    }

    public static final class TestApi {
        final java.util.List<String> reasons = new java.util.ArrayList<>();

        public java.util.Collection<TestConnection> onlineConnections() {
            return java.util.List.of(
                    new TestConnection(reasons),
                    new TestConnection(reasons)
            );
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
