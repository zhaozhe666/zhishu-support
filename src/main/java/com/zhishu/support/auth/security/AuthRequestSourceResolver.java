package com.zhishu.support.auth.security;

import com.zhishu.support.auth.config.AuthSourceProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * Resolves refresh quota keys without trusting arbitrary forwarding headers. The servlet container
 * must retain the socket peer (server.forward-headers-strategy=none). A configured proxy must strip
 * client-supplied forwarding headers, then set or append X-Forwarded-For with the address it observed.
 */
@Component
@EnableConfigurationProperties(AuthSourceProperties.class)
public class AuthRequestSourceResolver {
    private static final int MAX_HEADER_LENGTH = 2048;
    private static final int MAX_HOPS = 16;
    private final List<Network> trustedProxies;

    public AuthRequestSourceResolver(AuthSourceProperties properties) {
        trustedProxies = properties.trustedProxyCidrs().stream().map(Network::parse).toList();
    }

    public String resolve(HttpServletRequest request) {
        InetAddress peer = literal(request.getRemoteAddr());
        if (peer == null) {
            return "unknown";
        }
        if (!trusted(peer)) {
            return peer.getHostAddress();
        }
        List<InetAddress> chain = forwardedChain(request);
        if (chain == null || chain.isEmpty()) {
            return peer.getHostAddress();
        }
        InetAddress source = peer;
        for (int i = chain.size() - 1; i >= 0 && trusted(source); i--) {
            source = chain.get(i);
        }
        return source.getHostAddress();
    }

    private boolean trusted(InetAddress address) {
        return trustedProxies.stream().anyMatch(network -> network.contains(address));
    }

    private static List<InetAddress> forwardedChain(HttpServletRequest request) {
        var headers = request.getHeaders("X-Forwarded-For");
        List<InetAddress> chain = new ArrayList<>();
        int length = 0;
        while (headers != null && headers.hasMoreElements()) {
            String header = headers.nextElement();
            if (header == null || (length += header.length()) > MAX_HEADER_LENGTH) {
                return null;
            }
            for (String value : header.split(",", -1)) {
                if (chain.size() == MAX_HOPS) {
                    return null;
                }
                InetAddress address = literal(value.trim());
                if (address == null) {
                    return null;
                }
                chain.add(address);
            }
        }
        return chain;
    }

    /** No hostname, port, zone identifier or DNS lookup is accepted. */
    private static InetAddress literal(String value) {
        if (value == null || value.isEmpty() || value.length() > 45) {
            return null;
        }
        try {
            if (value.indexOf(':') >= 0) {
                // A colon forces the JDK's IPv6 literal parser; the character allow-list excludes
                // hostnames, brackets and scoped addresses before this call can be reached.
                return value.matches("[0-9A-Fa-f:.]+") ? InetAddress.getByName(value) : null;
            }
            String[] parts = value.split("\\.", -1);
            if (parts.length != 4) {
                return null;
            }
            byte[] bytes = new byte[4];
            for (int i = 0; i < parts.length; i++) {
                if (!parts[i].matches("0|[1-9][0-9]{0,2}")) {
                    return null;
                }
                int octet = Integer.parseInt(parts[i]);
                if (octet > 255) {
                    return null;
                }
                bytes[i] = (byte) octet;
            }
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException invalidLiteral) {
            return null;
        }
    }

    private record Network(byte[] address, int prefix) {
        static Network parse(String cidr) {
            if (cidr == null || cidr.length() > 64) {
                throw invalidCidr();
            }
            String[] parts = cidr.trim().split("/", -1);
            InetAddress address = parts.length <= 2 ? literal(parts[0]) : null;
            if (address == null || (parts.length == 2 && !parts[1].matches("[0-9]{1,3}"))) {
                throw invalidCidr();
            }
            int prefix = parts.length == 1 ? address.getAddress().length * 8 : Integer.parseInt(parts[1]);
            if (prefix > address.getAddress().length * 8) {
                throw invalidCidr();
            }
            return new Network(address.getAddress(), prefix);
        }

        boolean contains(InetAddress candidate) {
            byte[] bytes = candidate.getAddress();
            if (bytes.length != address.length) {
                return false;
            }
            for (int bit = 0; bit < prefix; bit++) {
                int mask = 1 << (7 - bit % 8);
                if ((bytes[bit / 8] & mask) != (address[bit / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }

        private static IllegalArgumentException invalidCidr() {
            return new IllegalArgumentException("认证可信代理必须是有效的数字 IP 地址或 CIDR");
        }
    }
}
