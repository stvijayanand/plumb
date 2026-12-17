package plumb.orchestrator;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * The body of every answer that isn't a success: {@code error} says what went wrong and, where it
 * helps, {@code reason} says why.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record ApiError(String error, String reason, String paymentId) {

    static ResponseEntity<Object> of(HttpStatus status, String error, String reason) {
        return ResponseEntity.status(status).body(new ApiError(error, reason, null));
    }

    static ResponseEntity<Object> invalid(String reason) {
        return of(HttpStatus.BAD_REQUEST, "invalid_request", reason);
    }
}
