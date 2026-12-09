package org.taniwha.security;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.taniwha.service.cleaning.CleaningTransactionFence;
import java.io.IOException;

@Component
public class CleaningTransactionBarrierFilter extends OncePerRequestFilter {
    private final CleaningTransactionFence fence;
    public CleaningTransactionBarrierFilter(CleaningTransactionFence fence) { this.fence = fence; }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/api/files/clean/transactions/") || path.startsWith("/node/")
                || path.startsWith("/v3/api-docs") || request.getMethod().equals("OPTIONS")) {
            chain.doFilter(request, response);
            return;
        }
        try (var ignored = fence.publicAccess()) {
            chain.doFilter(request, response);
        } catch (CleaningTransactionFence.Busy busy) {
            response.setStatus(503);
            response.setContentType("application/json");
            response.setHeader("Retry-After", "3");
            response.getWriter().write("{\"message\":\"A cleaning transaction is being resolved. Please retry shortly.\"}");
        }
    }
}
