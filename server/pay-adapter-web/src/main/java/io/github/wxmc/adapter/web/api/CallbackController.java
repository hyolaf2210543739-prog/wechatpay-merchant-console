package io.github.wxmc.adapter.web.api;

import io.github.wxmc.adapter.web.web.TraceIdFilter;
import io.github.wxmc.application.dto.CallbackAck;
import io.github.wxmc.application.service.CallbackApplicationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 回调网关（独立域名 + 独立路径，与业务服务分离，企划书 5.3 第 1 条）。
 *
 * <p>约定：</p>
 * <ul>
 *   <li>成功/重复 → HTTP 200 + {@code {"code":"SUCCESS"}}，微信停止重试；</li>
 *   <li>验签失败/报文超限 → 非 200，微信会重试（此时重试是好事：可能是我们证书缓存没刷新）；</li>
 *   <li>本类不做任何业务处理，也不查业务库。</li>
 * </ul>
 */
@RestController
public class CallbackController {

    private static final Logger LOG = LoggerFactory.getLogger(CallbackController.class);

    private final CallbackApplicationService callbackService;

    public CallbackController(CallbackApplicationService callbackService) {
        this.callbackService = callbackService;
    }

    @PostMapping("/notify/wechat/{merchantId}")
    public ResponseEntity<CallbackAck> wechatNotify(@PathVariable long merchantId,
                                                    @RequestBody(required = false) byte[] body,
                                                    HttpServletRequest request) {
        Map<String, String> headers = new HashMap<>();
        request.getHeaderNames().asIterator().forEachRemaining(name ->
            headers.put(name, request.getHeader(name)));
        byte[] payload = body == null ? new byte[0] : body;
        CallbackAck ack;
        try {
            ack = callbackService.ingest(merchantId, headers, payload, TraceIdFilter.currentTraceId());
        } catch (RuntimeException ex) {
            LOG.error("回调处理异常 merchantId={}", merchantId, ex);
            ack = CallbackAck.fail("内部错误");
        }
        if (ack.accepted()) {
            return ResponseEntity.ok(ack);
        }
        // 验签失败 = 401（我们会重试也无用）；平台证书不可用 = 503（微信侧等一下再来更好）
        return ResponseEntity.status(HttpStatus.valueOf(ack.httpStatus())).body(ack);
    }
}
