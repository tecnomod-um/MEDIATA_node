package org.taniwha.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.taniwha.service.cleaning.CleaningTransactionFence;
import org.taniwha.util.JwtTokenUtil;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class CleaningTransactionSecurityTest {
    @TempDir Path base;
    private static final String SECRET="synthetic-test-secret-at-least-thirty-two-bytes";
    private String token(String origin,String path,long expiry) {
        return Jwts.builder().issuer("mediata-orchestrator").subject("alice").audience().add(origin).and()
                .claim("token_use","cleaning_transaction").claim("operation_path",path).claim("body_hash","a".repeat(64))
                .expiration(new Date(System.currentTimeMillis()+expiry)).signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }
    @Test void transactionTokensAreRestrictedToNodeAndPhaseAndAreNotUserTokens() {
        var tokens=new JwtTokenUtil(); ReflectionTestUtils.setField(tokens,"secret",SECRET);
        ReflectionTestUtils.setField(tokens,"nodeId","https://node.test"); ReflectionTestUtils.setField(tokens,"expiration",3600L);
        String path="/api/files/clean/transactions/"+UUID.randomUUID()+"/prepare";
        String scoped=token("https://node.test",path,120000);
        assertThat(tokens.isCleaningTransactionToken(scoped,path)).isTrue();
        assertThat(tokens.isCleaningTransactionToken(scoped,path.replace("prepare","commit"))).isFalse();
        assertThat(tokens.isCleaningTransactionToken(scoped,"/api/files/delete")).isFalse();
        assertThat(tokens.isCleaningTransactionToken(token("https://other.test",path,120000),path)).isFalse();
        assertThat(tokens.isCleaningTransactionToken(token("https://node.test",path,-120000),path)).isFalse();
        assertThat(tokens.isCleaningTransactionToken(tokens.generateNodeAccessToken("alice"),path)).isFalse();
        assertThat(tokens.isNodeAccessToken(scoped)).isFalse();
    }
    @Test void barrierBlocksDatasetRequestsButAllowsProtocolRecoveryAndHealth() throws Exception {
        var fence=new CleaningTransactionFence(base.toString()); fence.acquire(UUID.randomUUID().toString());
        var filter=new CleaningTransactionBarrierFilter(fence);
        var response=new MockHttpServletResponse(); var chain=new MockFilterChain();
        filter.doFilter(new MockHttpServletRequest("GET","/api/files"),response,chain);
        assertThat(response.getStatus()).isEqualTo(503); assertThat(chain.getRequest()).isNull();
        for(String path:List.of("/node/health","/api/files/clean/transactions/"+UUID.randomUUID()+"/abort")) {
            chain=new MockFilterChain(); filter.doFilter(new MockHttpServletRequest("POST",path),new MockHttpServletResponse(),chain);
            assertThat(chain.getRequest()).isNotNull();
        }
    }
    @Test void preparingWaitsForInFlightPublicAccessAndRemainsBlockedAcrossRestart() throws Exception {
        var fence=new CleaningTransactionFence(base.toString()); String id=UUID.randomUUID().toString();
        var executor=Executors.newSingleThreadExecutor();
        try {
            Future<?> acquire;
            try(var access=fence.publicAccess()) {
                var started=new CountDownLatch(1);
                acquire=executor.submit(()->{started.countDown(); fence.acquire(id); return null;});
                assertThat(started.await(2,TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(()->acquire.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            }
            acquire.get(2,TimeUnit.SECONDS);
            var restarted=new CleaningTransactionFence(base.toString());
            assertThatThrownBy(restarted::publicAccess).isInstanceOf(CleaningTransactionFence.Busy.class);
            restarted.release(id); assertThat(restarted.blocked()).isFalse();
        } finally {executor.shutdownNow();}
    }
}
