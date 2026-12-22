package ru.savostov.sre_platform.recovery;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Authenticates the machine endpoint before reading/deserializing the request body. */
public class RecoveryWebhookFilter extends OncePerRequestFilter {
    public static final String PATH = "/api/webhooks/alertmanager";
    private final RecoverySettings settings;
    public RecoveryWebhookFilter(RecoverySettings settings) { this.settings = settings; }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) { return !(request.getContextPath() + PATH).equals(request.getRequestURI()); }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!settings.isEnabled()) { response.setStatus(503); return; }
        String supplied = request.getHeader("Authorization");
        String expected = "Bearer " + settings.getWebhookToken();
        if (settings.getWebhookToken().length() < 32 || supplied == null ||
                !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(401); return;
        }
        chain.doFilter(request, response);
    }
}
