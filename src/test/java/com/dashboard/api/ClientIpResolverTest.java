package com.dashboard.api;

import com.dashboard.api.web.ClientIpResolver;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpResolverTest {

    @Test
    void extractsFirstIpFromForwardedHeader() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Forwarded-For", " 203.0.113.10 , 10.0.0.1 ");
        req.setRemoteAddr("127.0.0.1");

        assertThat(ClientIpResolver.resolve(req)).isEqualTo("203.0.113.10");
    }

    @Test
    void truncatesOverlongForwardedIpTo64Chars() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Forwarded-For", "a".repeat(100));

        assertThat(ClientIpResolver.resolve(req)).hasSize(64);
    }

    @Test
    void fallsBackToRemoteAddrWhenForwardedIsMissingOrBlank() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Forwarded-For", "   ");
        req.setRemoteAddr("192.168.1.50");

        assertThat(ClientIpResolver.resolve(req)).isEqualTo("192.168.1.50");
    }

    @Test
    void returnsUnknownWhenRemoteAddrIsNull() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr(null);

        assertThat(ClientIpResolver.resolve(req)).isEqualTo("unknown");
    }
}
