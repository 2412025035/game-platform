package com.zyd.game.paymentserver.api;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 对回调请求设置 16 KiB 上限；同时覆盖 Content-Length 与 chunked 输入。
 *
 * <p><b>为什么在控制器之前</b>：渠道报文的完整内容要先读进内存才能验签（签名按原文计算）。
 * 不设上限时，一个超大请求就能把进程内存打满，而验签还没开始。
 *
 * <p>与 {@code loginserver} 的同名过滤器同型；不抽公共模块是因为它只有几十行，
 * 而抽出去会让两个独立进程多一条共享依赖。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CallbackRequestSizeFilter extends OncePerRequestFilter {

    static final int MAX_BODY_BYTES = 16 * 1024;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/pay/callback/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            response.sendError(HttpStatus.BAD_REQUEST.value(), "请求体过大");
            return;
        }
        filterChain.doFilter(new BoundedRequest(request), response);
    }

    private static final class BoundedRequest extends jakarta.servlet.http.HttpServletRequestWrapper {
        private BoundedBody body;

        private BoundedRequest(HttpServletRequest request) {
            super(request);
        }

        @Override
        public jakarta.servlet.ServletInputStream getInputStream() throws IOException {
            if (body == null) {
                body = new BoundedBody(super.getInputStream());
            }
            return body;
        }
    }

    private static final class BoundedBody extends jakarta.servlet.ServletInputStream {
        private final jakarta.servlet.ServletInputStream delegate;
        private int read;

        private BoundedBody(jakarta.servlet.ServletInputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(jakarta.servlet.ReadListener listener) {
            delegate.setReadListener(listener);
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = delegate.read(bytes, offset, length);
            if (count > 0) {
                count(count);
            }
            return count;
        }

        private void count(int n) throws IOException {
            read += n;
            if (read > MAX_BODY_BYTES) {
                throw new IOException("请求体超过上限");
            }
        }
    }
}
