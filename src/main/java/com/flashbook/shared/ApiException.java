package com.flashbook.shared;

public class ApiException extends RuntimeException {
    final int status;
    final String code;

    public ApiException(int status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public static ApiException missing() {
        return new ApiException(404, "NOT_FOUND", "Resource not found.");
    }

    public static ApiException conflict(String detail) {
        return new ApiException(409, "INVALID_STATE", detail);
    }

    public static ApiException invalid(String detail) {
        return new ApiException(400, "INVALID_REQUEST", detail);
    }
}
