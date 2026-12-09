package com.greytest.dto;

/** DTO phản hồi trạng thái sau khi đặt lại hoặc đổi mật khẩu thành công. */
public record PasswordActionResponse(String message, String token) {
    public PasswordActionResponse(String message) {
        this(message, null);
    }
}

