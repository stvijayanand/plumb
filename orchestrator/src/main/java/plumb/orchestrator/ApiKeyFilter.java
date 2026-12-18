package plumb.orchestrator;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authenticates merchant-facing requests by API key, {@code Authorization: Bearer <key>}: the
 * request's merchant comes from the key, never from its body. A missing or unknown key is a 401.
 * The admin API, health and PSP webhooks (signed by the PSP instead) are not merchant-facing.
 */
@Component
class ApiKeyFilter extends OncePerRequestFilter {

    /** The request attribute holding the authenticated merchant's id. */
    static final String MERCHANT_ID = "plumb.orchestrator.merchantId";

    private static final String BEARER = "Bearer ";

    private static final Logger log = LoggerFactory.getLogger(ApiKeyFilter.class);

    private final Merchants merchants;
    private final JsonMapper json;

    ApiKeyFilter(Merchants merchants, JsonMapper json) {
        this.merchants = merchants;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/admin/")
                || path.startsWith("/actuator/")
                || path.startsWith("/webhooks/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<String> merchantId;
        try {
            merchantId = merchant(request.getHeader(HttpHeaders.AUTHORIZATION));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // Before any PSP call: a retryable 503, as for any stall there (design doc section 10).
            log.warn("Postgres stalled authenticating a request", e);
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader(HttpHeaders.RETRY_AFTER, "1");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write(json.writeValueAsString(ApiError.SERVICE_UNAVAILABLE));
            return;
        }
        if (merchantId.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        request.setAttribute(MERCHANT_ID, merchantId.get());
        chain.doFilter(request, response);
    }

    private Optional<String> merchant(String authorization) {
        if (authorization == null || !authorization.startsWith(BEARER)) {
            return Optional.empty();
        }
        String key = authorization.substring(BEARER.length()).trim();
        return key.isEmpty() ? Optional.empty() : merchants.authenticate(key);
    }
}
