package live.tomato;

import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ErrorHandler extends ResponseEntityExceptionHandler {
    private static Map<String, Object> body(String code, String message) {
        return Map.of("error", Map.of("code", code, "message", message));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e) {
        return ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON).body(body(e.code, e.getMessage()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Object> denied(AccessDeniedException e) {
        return ResponseEntity.status(403).body(body("FORBIDDEN", "Not allowed for this role"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> other(Exception e) {
        LoggerFactory.getLogger(ErrorHandler.class).error("Unhandled", e);
        return ResponseEntity.status(500).body(body("INTERNAL", "Something went wrong"));
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception e, Object ignored, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        return ResponseEntity.status(status).headers(headers).body(body("BAD_REQUEST", "Invalid request"));
    }
}
