package com.zyd.game.loginserver.api;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestSizeFilterTest {

    private final RequestSizeFilter filter = new RequestSizeFilter();

    @Test
    void rejectsOversizedContentLengthBeforeCallingController() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login/auth");
        request.setContent(new byte[RequestSizeFilter.MAX_BODY_BYTES + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });

        assertEquals(400, response.getStatus());
    }

    @Test
    void rejectsOversizedChunkedBodyWhileReading() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login/auth");
        request.setContent(new byte[RequestSizeFilter.MAX_BODY_BYTES + 1]);
        HttpServletRequest chunked = new HttpServletRequestWrapper(request) {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThrows(IOException.class, () -> filter.doFilter(chunked, response, (req, res) -> {
            byte[] buffer = new byte[1024];
            while (req.getInputStream().read(buffer) >= 0) {
                // 读到上限必须失败，不能把完整超大 JSON 交给 Jackson。
            }
        }));
    }

    @Test
    void loginPathsAreFilteredAndOthersAreNot() {
        MockHttpServletRequest login = new MockHttpServletRequest("POST", "/login/choose");
        MockHttpServletRequest metrics = new MockHttpServletRequest("POST", "/h5/metrics/client");
        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/actuator/health");
        assertEquals(false, filter.shouldNotFilter(login));
        assertEquals(false, filter.shouldNotFilter(metrics));
        assertEquals(true, filter.shouldNotFilter(health));
    }
}
