package io.github.wxmc.adapter.web.idempotency;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 响应体捕获包装器：先缓冲，再一次性写给真实响应。
 *
 * <p>这样"是否要缓存到幂等存储"可以在拿到状态码与响应体之后再决定。</p>
 */
public class CapturingResponseWrapper extends HttpServletResponseWrapper {

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
    private PrintWriter writer;
    private ServletOutputStream outputStream;
    private boolean flushed;

    public CapturingResponseWrapper(HttpServletResponse response) {
        super(response);
    }

    public byte[] captured() {
        if (writer != null) {
            writer.flush();
        }
        return buffer.toByteArray();
    }

    public void flushTo(HttpServletResponse target) throws IOException {
        target.setContentLength(captured().length);
        target.getOutputStream().write(captured());
        target.flushBuffer();
        flushed = true;
    }

    public boolean wasFlushed() {
        return flushed;
    }

    @Override
    public ServletOutputStream getOutputStream() {
        if (outputStream == null) {
            outputStream = new ServletOutputStream() {
                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setWriteListener(WriteListener writeListener) {
                    throw new UnsupportedOperationException("异步写出未启用");
                }

                @Override
                public void write(int b) {
                    buffer.write(b);
                }
            };
        }
        return outputStream;
    }

    @Override
    public PrintWriter getWriter() {
        if (writer == null) {
            Charset charset = getCharacterEncoding() == null ? StandardCharsets.UTF_8
                : Charset.forName(getCharacterEncoding());
            writer = new PrintWriter(new OutputStreamWriter(getOutputStream(), charset), true);
        }
        return writer;
    }

    @Override
    public void flushBuffer() {
        // 拦截：真实响应只在最后统一 flush 一次
        if (writer != null) {
            writer.flush();
        }
    }
}
