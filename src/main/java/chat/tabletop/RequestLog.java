package chat.tabletop;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RequestLog extends OncePerRequestFilter {
    static final String HEADER = "X-Request-ID";
    static final String REQUEST_ID = "request_id";
    private static final Logger LOG = LoggerFactory.getLogger(RequestLog.class);
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT");
    private static final Set<String> HEALTH_PATHS = Set.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness");
    private static final String ACCESS_MESSAGE = "http_request method={} route={} status={} duration_ms={}";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString();
        response.setHeader(HEADER, requestId);
        long startedAt = System.nanoTime();
        int status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        try (var context = MDC.putCloseable(REQUEST_ID, requestId)) {
            try {
                chain.doFilter(request, response);
                status = response.getStatus();
            } catch (ServletException | IOException | RuntimeException | Error error) {
                if (response.isCommitted()) status = response.getStatus();
                logFailure(error);
                throw error;
            } finally {
                logRequest(request, status, startedAt);
            }
        }
    }

    private static void logRequest(HttpServletRequest request, int status, long startedAt) {
        if (status < 400 && HEALTH_PATHS.contains(request.getRequestURI())) return;
        String method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";
        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = mapping instanceof String pattern ? pattern : "unmatched";
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        if (status >= 500) {
            LOG.error(ACCESS_MESSAGE, method, route, status, duration);
        } else {
            LOG.info(ACCESS_MESSAGE, method, route, status, duration);
        }
    }

    private static void logFailure(Throwable error) {
        // Exception messages can contain user data. Record the cause types and code locations only.
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 5; depth++, cause = cause.getCause()) {
            String frames = Arrays.stream(cause.getStackTrace()).limit(16)
                    .map(StackTraceElement::toString).collect(Collectors.joining(";"));
            LOG.error("http_request_failure depth={} exception={} frames={}", depth, cause.getClass().getName(), frames);
        }
    }
}
