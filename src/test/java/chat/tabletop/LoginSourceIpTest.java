package chat.tabletop;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoginSourceIpTest {
    @Test
    void directConnectionsUseTheSocketPeerEvenWhenWrappedByForwarding() {
        var source = new LoginSourceIp("proxy-secret", "");
        var direct = request("198.51.100.10", Map.of("X-Trpg-Client-IP", List.of("192.0.2.1"),
                "X-Trpg-Proxy-Key", List.of("wrong"), "X-Real-IP", List.of("192.0.2.2")));
        var wrapped = new HttpServletRequestWrapper(direct) {
            @Override
            public String getRemoteAddr() { return "192.0.2.3"; }
        };
        assertEquals("198.51.100.10", source.get(wrapped));
        assertEquals("fe80::1", source.get(request("fe80::1%eth0", Map.of())));
    }

    @Test
    void authenticatedProxyUsesOneNumericAddress() {
        var source = new LoginSourceIp("proxy-secret", "");
        var key = List.of("proxy-secret");
        assertEquals("198.51.100.20", source.get(request("10.0.0.5",
                Map.of("X-Trpg-Proxy-Key", key, "X-Trpg-Client-IP", List.of("198.51.100.20")))));
        assertEquals("2001:db8:0:0:0:0:0:1", source.get(request("10.0.0.5",
                Map.of("X-Trpg-Proxy-Key", key, "X-Trpg-Client-IP", List.of("2001:db8::1")))));

        for (var invalid : List.of(List.of("198.51.100.20", "198.51.100.21"),
                List.of("198.51.100.20, 198.51.100.21"), List.of("example.com"), List.of("198.51.100.20/24"),
                List.of("2001:db8:::1"), List.of("300.51.100.20"))) {
            assertEquals("10.0.0.5", source.get(request("10.0.0.5",
                    Map.of("X-Trpg-Proxy-Key", key, "X-Trpg-Client-IP", invalid))));
        }
        assertEquals("10.0.0.5", source.get(request("10.0.0.5",
                Map.of("X-Trpg-Proxy-Key", List.of("proxy-secret", "proxy-secret"),
                        "X-Trpg-Client-IP", List.of("198.51.100.20")))));
    }

    @Test
    void composeProxyUsesOnlyTheOverwrittenHeaderFromAConfiguredPeer() {
        var source = new LoginSourceIp("", "127.0.0.1, 192.0.2.10");
        var headers = Map.of("X-Real-IP", List.of("198.51.100.30"), "X-Trpg-Client-IP", List.of("198.51.100.31"));
        assertEquals("198.51.100.30", source.get(request("127.0.0.1", headers)));
        assertEquals("127.0.0.2", source.get(request("127.0.0.2", headers)));
    }

    private static HttpServletRequest request(String peer, Map<String, List<String>> headers) {
        return (HttpServletRequest) Proxy.newProxyInstance(HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getRemoteAddr" -> peer;
                    case "getHeaders" -> Collections.enumeration(headers.getOrDefault(args[0], List.of()));
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
