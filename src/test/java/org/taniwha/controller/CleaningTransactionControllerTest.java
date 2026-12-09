package org.taniwha.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.taniwha.dto.CleaningTransactionDTO.*;
import org.taniwha.service.cleaning.CleaningTransactionStore;
import org.taniwha.util.JwtTokenUtil;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CleaningTransactionControllerTest {
    private static final String SECRET="synthetic-test-secret-at-least-thirty-two-bytes";
    private final String id=UUID.randomUUID().toString();
    private final String path="/api/files/clean/transactions/"+id+"/prepare";
    private final String body="{\"files\":[{\"name\":\"a.csv\",\"sourceVersion\":\""+"a".repeat(64)+"\",\"options\":{\"trimWhitespace\":true}}]}";
    private final CleaningTransactionStore store=mock(CleaningTransactionStore.class);
    private final JwtTokenUtil tokens=new JwtTokenUtil();
    private MockMvc mvc;
    @BeforeEach void setup() {
        ReflectionTestUtils.setField(tokens,"secret",SECRET); ReflectionTestUtils.setField(tokens,"nodeId","https://node.test");
        mvc=MockMvcBuilders.standaloneSetup(new CleaningTransactionController(store,tokens,new ObjectMapper())).build();
    }
    private String token(String operation,String payload) throws Exception {
        return Jwts.builder().issuer("mediata-orchestrator").subject("alice").audience().add("https://node.test").and()
                .claim("token_use","cleaning_transaction").claim("operation_path",operation)
                .claim("body_hash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8))))
                .expiration(new Date(System.currentTimeMillis()+120000)).signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }
    @Test void acceptsOnlyTheExactSignedBodyAndDispatchesTypedOptions() throws Exception {
        when(store.prepare(eq(id),eq("alice"),anyString(),any())).thenReturn(new Status(id,"PREPARED"));
        mvc.perform(post(path).header("Authorization","Bearer "+token(path,body)).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PREPARED"));
        verify(store).prepare(eq(id),eq("alice"),anyString(),argThat(request->request.files().size()==1 && request.files().get(0).options().isTrimWhitespace()));
    }
    @Test void modifiedBodiesWrongPhasesAndOrdinaryAccessTokensCannotExecutePhases() throws Exception {
        for(String authorization:List.of(token(path,body+" "),token(path.replace("prepare","commit"),body),tokens.generateNodeAccessToken("alice"))) {
            mvc.perform(post(path).header("Authorization","Bearer "+authorization).contentType("application/json").content(body))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(store);
    }
    @Test void malformedPayloadAndOwnershipErrorsHaveExplicitResponses() throws Exception {
        mvc.perform(post(path).header("Authorization","Bearer "+token(path,"{")).contentType("application/json").content("{"))
                .andExpect(status().isBadRequest());
        when(store.prepare(anyString(),anyString(),anyString(),any())).thenThrow(new org.springframework.security.access.AccessDeniedException("private detail"));
        mvc.perform(post(path).header("Authorization","Bearer "+token(path,body)).contentType("application/json").content(body))
                .andExpect(status().isForbidden()).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private detail"))));
    }
    @Test void statusAndInvalidTransitionsAreDispatchedWithoutChangingPayloadIdentity() throws Exception {
        String statusPath=path.replace("prepare","status");
        when(store.action(id,"alice","status")).thenReturn(new Status(id,"APPLIED"));
        mvc.perform(post(statusPath).header("Authorization","Bearer "+token(statusPath,"{}")).contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("APPLIED"));
        when(store.action(id,"alice","status")).thenThrow(new IllegalArgumentException("Unknown cleaning transaction."));
        mvc.perform(post(statusPath).header("Authorization","Bearer "+token(statusPath,"{}")).contentType("application/json").content("{}"))
                .andExpect(status().isUnprocessableEntity());
    }
}
