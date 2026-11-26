package com.easyshell.server.common.result;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

@Data
public class R<T> {

    private int code;
    private String message;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String errorCode;
    private T data;

    private R() {}

    public static <T> R<T> ok() {
        return ok(null);
    }

    public static <T> R<T> ok(T data) {
        R<T> r = new R<>();
        r.setCode(200);
        r.setMessage("success");
        r.setData(data);
        return r;
    }

    public static <T> R<T> fail(String message) {
        return fail(500, message);
    }

    public static <T> R<T> fail(int code, String message) {
        return fail(code, message, null);
    }

    public static <T> R<T> fail(int code, String message, String errorCode) {
        R<T> r = new R<>();
        r.setCode(code);
        r.setMessage(message);
        r.setErrorCode(errorCode);
        return r;
    }

    public static <T> R<T> of(int code, String message, T data) {
        R<T> r = new R<>();
        r.setCode(code);
        r.setMessage(message);
        r.setData(data);
        return r;
    }
}
