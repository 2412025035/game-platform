package com.zyd.game.paymentserver.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 回调体大小限制：Content-Length 与 chunked 两条路径都要挡住。 */
class CallbackRequestSizeFilterTest {

    private final CallbackRequestSizeFilter filter = new CallbackRequestSizeFilter();

    @Test
    void rejectsOversizedContentLengthBeforeCallingController() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay/callback/hmac");
        request.setContent(new byte[CallbackRequestSizeFilter.MAX_BODY_BYTES + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> { });

        assertEquals(400, response.getStatus());
    }

    @Test
    void rejectsOversizedChunkedBodyWhileReading() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/pay/callback/hmac");
        request.setContent(new byte[CallbackRequestSizeFilter.MAX_BODY_BYTES + 1]);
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
                // 读到上限必须失败。
            }
        }));
    }

    @Test
    void callbackPathsAreFilteredAndOthersAreNot() {
        MockHttpServletRequest callback = new MockHttpServletRequest("POST", "/pay/callback/hmac");
        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/actuator/health");
        assertEquals(false, filter.shouldNotFilter(callback));
        assertEquals(true, filter.shouldNotFilter(health));
    }
}
