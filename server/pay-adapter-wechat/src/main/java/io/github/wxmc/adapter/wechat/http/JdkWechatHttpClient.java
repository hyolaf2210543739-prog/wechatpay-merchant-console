package io.github.wxmc.adapter.wechat.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 生产用 HTTP 实现（{@code java.net.http.HttpClient}）。
 *
 * <p><b>设计理由（企划书 11.4 传输安全）</b>：</p>
 * <ul>
 *   <li>只用 JDK 默认 {@code SSLContext}：证书链与主机名校验由 JDK 完成，
 *       本类没有任何可以关闭校验的开关，从结构上杜绝 {@code trustAllCerts}；</li>
 *   <li>强制 {@code https}：把"某次调试把地址改成 http"的可能性挡在入口；</li>
 *   <li>不跟随重定向：账单 {@code download_url} 与 API 都不应重定向，
 *       跟随重定向等于把请求目标交给响应方决定（SSRF 的一个入口，企划书 11.6 A10）；</li>
 *   <li>响应体上限：防止异常响应把堆内存打满，超限直接失败并标记为不可重试；</li>
 *   <li>按 {@code Content-Encoding} 解 gzip：微信账单下载有时返回 gzip。</li>
 * </ul>
 *
 * <p>本类是无状态的，可安全被多个线程共享。</p>
 */
public final class JdkWechatHttpClient implements WechatHttpClient {

    private static final Logger LOG = LoggerFactory.getLogger(JdkWechatHttpClient.class);

    private static final String CHANNEL_CODE_NETWORK = "NETWORK_ERROR";
    private static final String CHANNEL_CODE_TIMEOUT = "NETWORK_TIMEOUT";
    private static final String CHANNEL_CODE_TOO_LARGE = "RESPONSE_TOO_LARGE";

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final int maxResponseBytes;

    public JdkWechatHttpClient(Duration connectTimeout, Duration requestTimeout, int maxResponseBytes) {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes 必须为正数");
        }
        this.requestTimeout = requestTimeout;
        this.maxResponseBytes = maxResponseBytes;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_2)
            .build();
    }

    @Override
    public WechatHttpResponse execute(WechatHttpRequest request) {
        URI uri = parseHttpsUri(request.url());
        try {
            java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .method(request.method().verb(), bodyPublisher(request));
            request.headers().forEach(builder::header);
            java.net.http.HttpResponse<InputStream> response = httpClient.send(builder.build(),
                java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            byte[] body = readCapped(response.body());
            byte[] decoded = gunzipIfNeeded(response.headers().firstValue("Content-Encoding").orElse(""), body);
            return WechatHttpResponse.of(response.statusCode(), flatten(response.headers().map()), decoded);
        } catch (HttpTimeoutException ex) {
            LOG.warn("微信支付请求超时: {} {}", request.method(), request.url());
            throw new WechatHttpTransportException(CHANNEL_CODE_TIMEOUT, "请求微信支付超时", true, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new WechatHttpTransportException(CHANNEL_CODE_NETWORK, "请求微信支付被中断", true, ex);
        } catch (IOException ex) {
            LOG.warn("微信支付网络失败: {} {} cause={}", request.method(), request.url(), ex.toString());
            throw new WechatHttpTransportException(CHANNEL_CODE_NETWORK, "请求微信支付网络失败", true, ex);
        }
    }

    private static java.net.http.HttpRequest.BodyPublisher bodyPublisher(WechatHttpRequest request) {
        if (request.method() == WechatHttpMethod.GET || request.body().length == 0) {
            return java.net.http.HttpRequest.BodyPublishers.noBody();
        }
        return java.net.http.HttpRequest.BodyPublishers.ofByteArray(request.body());
    }

    private URI parseHttpsUri(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException ex) {
            throw new WechatHttpTransportException(CHANNEL_CODE_NETWORK, "URL 不合法", false, ex);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            // 支付类请求绝不允许明文传输；这里直接失败而不是自动升级成 https，避免"静默改语义"。
            throw new WechatHttpTransportException(CHANNEL_CODE_NETWORK, "只允许 https 请求", false, null);
        }
        return uri;
    }

    private byte[] readCapped(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(64 * 1024, maxResponseBytes));
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxResponseBytes) {
                    throw new WechatHttpTransportException(CHANNEL_CODE_TOO_LARGE,
                        "响应体超过上限 " + maxResponseBytes + " 字节", false, null);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static byte[] gunzipIfNeeded(String contentEncoding, byte[] body) {
        boolean gzipHeader = body.length > 2 && (body[0] & 0xFF) == 0x1F && (body[1] & 0xFF) == 0x8B;
        boolean gzipDeclared = contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip");
        if (!gzipDeclared && !gzipHeader) {
            return body;
        }
        try (GZIPInputStream in = new GZIPInputStream(new java.io.ByteArrayInputStream(body))) {
            return in.readAllBytes();
        } catch (IOException ex) {
            // 解压失败不在这里抛：保留原始字节，交给上层按"账单格式非法"处理并留证据。
            LOG.warn("响应声明/疑似 gzip 但解压失败，保留原始字节: {}", ex.toString());
            return body;
        }
    }

    private static Map<String, String> flatten(Map<String, List<String>> headers) {
        Map<String, String> flat = new LinkedHashMap<>();
        headers.forEach((name, values) -> flat.put(name, String.join(",", new ArrayList<>(values))));
        return flat;
    }
}
