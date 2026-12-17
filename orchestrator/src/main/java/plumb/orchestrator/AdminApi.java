package plumb.orchestrator;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The admin API, for development only and unauthenticated, like the simulator's (spec #91).
 * Merchants for now; the simulated clock and analyst decisions come later.
 */
@RestController
@RequestMapping("/admin")
class AdminApi {

    record CreateMerchant(String merchantId, String tier, String apiKey) {}

    private final Merchants merchants;

    AdminApi(Merchants merchants) {
        this.merchants = merchants;
    }

    /**
     * Creates a merchant with its tier and API key and opens its ledger accounts: 201. A merchant
     * that exists already is left as it is: 200 with it.
     */
    @PostMapping("/merchants")
    ResponseEntity<Object> createMerchant(@RequestBody CreateMerchant request) {
        if (blank(request.merchantId()) || request.merchantId().length() > 255) {
            return ApiError.invalid("merchant_id_required");
        }
        if (blank(request.apiKey())) {
            return ApiError.invalid("api_key_required");
        }
        if (blank(request.tier()) || !merchants.tierExists(request.tier())) {
            return ApiError.invalid("unknown_tier");
        }
        Merchants.Created created =
                merchants.create(request.merchantId(), request.tier(), request.apiKey());
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(created.merchant());
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
