package org.taniwha.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.taniwha.dto.CleaningTransactionDTO.*;
import org.taniwha.service.cleaning.CleaningTransactionStore;
import org.taniwha.util.JwtTokenUtil;
import java.security.MessageDigest;
import java.util.HexFormat;

@RestController
@RequestMapping("/api/files/clean/transactions")
public class CleaningTransactionController {
    private final CleaningTransactionStore transactions;
    private final JwtTokenUtil tokens;
    private final ObjectMapper json;
    public CleaningTransactionController(CleaningTransactionStore transactions, JwtTokenUtil tokens, ObjectMapper json) {
        this.transactions=transactions; this.tokens=tokens; this.json=json;
    }
    @PostMapping("/{transaction}/{action}")
    public Status phase(@PathVariable String transaction, @PathVariable String action, @RequestBody byte[] body,
                        @RequestHeader("Authorization") String authorization, HttpServletRequest request) throws Exception {
        String path=request.getRequestURI().substring(request.getContextPath().length());
        String token=authorization.startsWith("Bearer ")?authorization.substring(7):"";
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        if (!tokens.isCleaningTransactionToken(token,path) || !hash.equals(tokens.getClaimAsString(token,"body_hash")))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"A scoped coordinator request is required.");
        String actor=tokens.getUsernameFromToken(token);
        return action.equals("prepare")?transactions.prepare(transaction,actor,hash,json.readValue(body,Prepare.class))
                :transactions.action(transaction,actor,action);
    }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<java.util.Map<String,String>> invalid(IllegalArgumentException failure) {
        return ResponseEntity.unprocessableEntity().body(java.util.Map.of("message",failure.getMessage()));
    }
    @ExceptionHandler({com.fasterxml.jackson.core.JsonProcessingException.class, org.springframework.http.converter.HttpMessageNotReadableException.class})
    public ResponseEntity<java.util.Map<String,String>> malformed(Exception failure) {
        return ResponseEntity.badRequest().body(java.util.Map.of("message","Invalid cleaning transaction payload."));
    }
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<java.util.Map<String,String>> wrongOwner(Exception failure) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(java.util.Map.of("message","Cleaning transaction authorization failed."));
    }
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<java.util.Map<String,String>> denied(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(java.util.Map.of("message","Cleaning transaction authorization failed."));
    }
}
