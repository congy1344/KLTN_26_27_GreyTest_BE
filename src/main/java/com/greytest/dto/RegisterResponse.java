package com.greytest.dto;

/** DTO phản hồi khi người dùng khởi tạo đăng ký tài khoản và nhận mã OTP qua email. */
public record RegisterResponse(
        String message,
        boolean mailSent,
        String devOtp) {

    public RegisterResponse(String message, boolean mailSent) {
        this(message, mailSent, null);
    }
}
