package plumb.pspsimulator;

import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/** A body that isn't valid JSON for its call is a 400, like any other invalid request. */
@RestControllerAdvice
final class MalformedRequests {

    private final String psp;

    MalformedRequests(SimulatorProperties properties) {
        this.psp = properties.name();
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Object> unreadable(HttpMessageNotReadableException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnrecognizedPropertyException) {
                return Reply.invalid(psp, "unknown_field").toResponse();
            }
        }
        return Reply.invalid(psp, "malformed_body").toResponse();
    }
}
