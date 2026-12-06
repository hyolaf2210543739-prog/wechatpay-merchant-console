package io.github.wxmc.application.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.wxmc.domain.common.DomainException;
import io.github.wxmc.domain.common.ErrorCodes;
import java.util.Objects;

/**
 * 回调任务与"解密后报文"的双向编解码。
 *
 * <p>落库格式：{@code {"task": {...}, "raw": "<渠道解密后的 JSON 字符串>"}}。
 * 这样既满足"notify_log 存解密明文"的可审计要求，又保留了可重放的标准化任务。</p>
 */
public class NotifyTaskCodec {

    private final ObjectMapper objectMapper;

    public NotifyTaskCodec(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public String encode(NotifyTask task, String decryptedJson) {
        ObjectNode root = objectMapper.createObjectNode();
        root.set("task", objectMapper.valueToTree(task));
        root.put("raw", decryptedJson);
        try {
            return objectMapper.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            throw new DomainException(ErrorCodes.INTERNAL_ERROR, "回调任务序列化失败");
        }
    }

    public NotifyTask decode(String storedJson) {
        try {
            JsonNode node = objectMapper.readTree(storedJson).get("task");
            if (node == null) {
                throw new DomainException(ErrorCodes.INTERNAL_ERROR, "回调日志缺少任务载荷");
            }
            return objectMapper.treeToValue(node, NotifyTask.class);
        } catch (JsonProcessingException ex) {
            throw new DomainException(ErrorCodes.BILL_FORMAT_INVALID, "回调日志无法解析");
        }
    }
}
