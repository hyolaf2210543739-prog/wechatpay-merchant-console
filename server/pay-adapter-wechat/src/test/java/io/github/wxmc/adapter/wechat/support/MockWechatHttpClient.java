package io.github.wxmc.adapter.wechat.support;

import io.github.wxmc.adapter.wechat.http.WechatHttpClient;
import io.github.wxmc.adapter.wechat.http.WechatHttpRequest;
import io.github.wxmc.adapter.wechat.http.WechatHttpResponse;
import io.github.wxmc.adapter.wechat.http.WechatHttpTransportException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 记忆型 HTTP 替身：按顺序返回预置响应，并记录所有请求（测试专用）。
 *
 * <p>保证 {@code mvn verify} 全程零外网访问；同时因为请求被记录下来，
 * 测试可以断言"签名头存在"、"partner 路径对不对"、"GET 有没有带 body"这些
 * 只有真实报文才能验证的事情。</p>
 */
public final class MockWechatHttpClient implements WechatHttpClient {

    private final Deque<Function<WechatHttpRequest, WechatHttpResponse>> responders = new ArrayDeque<>();
    private final List<WechatHttpRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger callCount = new AtomicInteger();
    private final Function<WechatHttpRequest, WechatHttpResponse> fallback;

    public MockWechatHttpClient() {
        this(request -> WechatHttpResponse.of(500, Map.of(), "{\"code\":\"SYSTEM_ERROR\"}".getBytes(
            StandardCharsets.UTF_8)));
    }

    public MockWechatHttpClient(Function<WechatHttpRequest, WechatHttpResponse> fallback) {
        this.fallback = fallback;
    }

    public static MockWechatHttpClient withDefaults() {
        return new MockWechatHttpClient();
    }

    /** 预置一个 JSON 成功响应。 */
    public MockWechatHttpClient enqueueJson(String json) {
        return enqueueStatus(200, json);
    }

    public MockWechatHttpClient enqueueStatus(int status, String body) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        return enqueue(request -> WechatHttpResponse.of(status, headers,
            body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8)));
    }

    public MockWechatHttpClient enqueueBytes(int status, byte[] body, Map<String, String> headers) {
        return enqueue(request -> WechatHttpResponse.of(status, headers, body));
    }

    public MockWechatHttpClient enqueueTransportFailure(String channelCode, boolean retryable) {
        return enqueue(request -> {
            throw new WechatHttpTransportException(channelCode, "模拟网络失败", retryable, null);
        });
    }

    public MockWechatHttpClient enqueue(Function<WechatHttpRequest, WechatHttpResponse> responder) {
        responders.addLast(responder);
        return this;
    }

    @Override
    public WechatHttpResponse execute(WechatHttpRequest request) {
        callCount.incrementAndGet();
        requests.add(request);
        Function<WechatHttpRequest, WechatHttpResponse> responder;
        synchronized (responders) {
            responder = responders.pollFirst();
        }
        return responder == null ? fallback.apply(request) : responder.apply(request);
    }

    public int callCount() {
        return callCount.get();
    }

    public List<WechatHttpRequest> requests() {
        return List.copyOf(requests);
    }

    public WechatHttpRequest request(int index) {
        return requests.get(index);
    }

    public WechatHttpRequest lastRequest() {
        return requests.isEmpty() ? null : requests.get(requests.size() - 1);
    }

    public void reset() {
        requests.clear();
        synchronized (responders) {
            responders.clear();
        }
        callCount.set(0);
    }
}
