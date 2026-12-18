package com.easyshell.server.common.exception;

import lombok.Getter;

@Getter
public class BusinessException extends RuntimeException {

    private final int code;
    private final String errorCode;

    public static BusinessException coded(int status, String errorCode) {
        return new BusinessException(status, errorCode, errorCode);
    }

    public BusinessException(String message) {
        this(500, null, message);
    }

    public BusinessException(int code, String message) {
        this(code, null, message);
    }

    public BusinessException(int code, String errorCode, String message) {
        super(message);
        this.code = code;
        this.errorCode = errorCode;
    }
}
