package plumb.orchestrator;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates merchant-facing requests by API key, {@code Authorization: Bearer <key>}: the
 * request's merchant comes from the key, never from its body. A missing or unknown key is a 401.
 * The admin API and health are not merchant-facing.
 */
@Component
class ApiKeyFilter extends OncePerRequestFilter {

    /** The request attribute holding the authenticated merchant's id. */
    static final String MERCHANT_ID = "plumb.orchestrator.merchantId";

    private static final String BEARER = "Bearer ";

    private final Merchants merchants;

    ApiKeyFilter(Merchants merchants) {
        this.merchants = merchants;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/admin/") || path.startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Optional<String> merchantId = merchant(request.getHeader(HttpHeaders.AUTHORIZATION));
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
