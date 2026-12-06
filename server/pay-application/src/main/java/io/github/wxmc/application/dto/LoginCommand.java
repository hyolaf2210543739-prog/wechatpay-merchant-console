package io.github.wxmc.application.dto;

/**
 * 登录命令。
 */
public record LoginCommand(String username, String password, String ip, String userAgent) {
}
