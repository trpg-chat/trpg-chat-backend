package chat.tabletop;

import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class LoginSourceIp {
    private static final String PROXY_KEY = "X-Trpg-Proxy-Key";
    private static final String CLIENT_IP = "X-Trpg-Client-IP";
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:.]{2,45}");
    private final byte[] proxyKey;
    private final List<String> proxyHosts;

    LoginSourceIp(@Value("${chat.login-proxy-key}") String proxyKey,
                  @Value("${chat.login-proxy-hosts}") String proxyHosts) {
        this.proxyKey = proxyKey.getBytes(StandardCharsets.UTF_8);
        this.proxyHosts = Arrays.stream(proxyHosts.split(",")).map(String::strip).filter(host -> !host.isEmpty()).toList();
    }

    String get(HttpServletRequest request) {
        // Read the socket peer before Spring's forwarded-header wrapper maps the public headers.
        while (request instanceof ServletRequestWrapper wrapper) {
            request = (HttpServletRequest) wrapper.getRequest();
        }
        String peer = request.getRemoteAddr();
        int scope = peer.indexOf('%');
        if (scope >= 0) peer = peer.substring(0, scope);

        InetAddress client = null;
        if (validKey(singleHeader(request, PROXY_KEY))) {
            client = numericAddress(singleHeader(request, CLIENT_IP));
        } else if (trustedPeer(peer)) {
            // Both existing and updated Compose proxies overwrite X-Real-IP.
            client = numericAddress(singleHeader(request, "X-Real-IP"));
        }
        return client == null ? peer : client.getHostAddress();
    }

    private boolean validKey(String supplied) {
        return proxyKey.length > 0 && supplied != null
                && MessageDigest.isEqual(proxyKey, supplied.getBytes(StandardCharsets.UTF_8));
    }

    private boolean trustedPeer(String peer) {
        if (proxyHosts.isEmpty()) return false;
        InetAddress remote = numericAddress(peer);
        for (String host : proxyHosts) {
            try {
                if (Arrays.asList(InetAddress.getAllByName(host)).contains(remote)) return true;
            } catch (UnknownHostException unavailable) {
                // A configured proxy may be restarting and temporarily absent from DNS.
            }
        }
        return false;
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    private static InetAddress numericAddress(String value) {
        if (value == null) return null;
        boolean ipv6 = value.indexOf(':') >= 0;
        if (!(ipv6 ? IPV6 : IPV4).matcher(value).matches()) return null;
        try {
            return InetAddress.getByName(value);
        } catch (UnknownHostException invalid) {
            return null;
        }
    }
}
