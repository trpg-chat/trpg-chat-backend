package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class RequestLogTest {
    @Test
    void logsResponsesAndFailuresWithServerGeneratedRequestIds() throws Exception {
        var appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        var logger = (Logger) LoggerFactory.getLogger(RequestLog.class);
        appender.start();
        try (var app = (ServletWebServerApplicationContext) new SpringApplicationBuilder(TestConfig.class)
                .run("--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off");
                var client = HttpClient.newHttpClient()) {
            logger.addAppender(appender);
            String base = "http://127.0.0.1:" + app.getWebServer().getPort();
            var success = get(client, base + "/api/items/private-path?token=private-query");
            var rejection = get(client, base + "/api/rejected");
            var failure = get(client, base + "/api/failure");
            var health = get(client, base + "/actuator/health");

            assertEquals(200, success.statusCode());
            assertEquals(403, rejection.statusCode());
            assertEquals(500, failure.statusCode());
            assertEquals(200, health.statusCode());
            assertNotEquals(requestId(success), requestId(rejection));

            List<ILoggingEvent> accessLogs = appender.list.stream()
                    .filter(event -> event.getFormattedMessage().startsWith("http_request ")).toList();
            assertEquals(3, accessLogs.size());
            assertAccess(accessLogs, success, "route=/api/items/{item} status=200");
            assertAccess(accessLogs, rejection, "route=/api/rejected status=403");
            assertAccess(accessLogs, failure, "route=/api/failure status=500");
            assertTrue(appender.list.stream().anyMatch(event -> hasRequestId(event, failure)
                    && event.getFormattedMessage().contains("exception=java.lang.IllegalStateException")
                    && event.getFormattedMessage().contains("RequestLogTest$TestController.failure")));
            assertFalse(appender.list.stream().anyMatch(event -> event.getFormattedMessage().contains("private-")));
            assertFalse(appender.list.stream().anyMatch(event -> hasRequestId(event, health)));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header(RequestLog.HEADER, "client-supplied").GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String requestId(HttpResponse<?> response) {
        return UUID.fromString(response.headers().firstValue(RequestLog.HEADER).orElseThrow()).toString();
    }

    private static boolean hasRequestId(ILoggingEvent event, HttpResponse<?> response) {
        return requestId(response).equals(event.getMDCPropertyMap().get(RequestLog.REQUEST_ID));
    }

    private static void assertAccess(List<ILoggingEvent> logs, HttpResponse<?> response, String expected) {
        assertTrue(logs.stream().anyMatch(event -> hasRequestId(event, response)
                && event.getFormattedMessage().contains(expected + " duration_ms=")));
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class})
    @Import({RequestLog.class, ApiErrors.class, TestController.class})
    static class TestConfig {}

    @RestController
    static class TestController {
        @GetMapping({"/api/items/{item}", "/actuator/health"})
        String ok() { return "ok"; }

        @GetMapping("/api/rejected")
        String rejected() { throw ApiException.forbidden(); }

        @GetMapping("/api/failure")
        String failure() { throw new IllegalStateException("private-detail"); }
    }
}
