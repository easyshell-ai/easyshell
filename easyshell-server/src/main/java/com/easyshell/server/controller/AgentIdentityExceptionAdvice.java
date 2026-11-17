package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Jackson exceptions can retain the submitted secret; never log/echo parsing diagnostics. */
@Order(-100)
@RestControllerAdvice(assignableTypes = AgentIdentityController.class)
public class AgentIdentityExceptionAdvice {
    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> invalidRequest(Exception ignored) {
        return R.fail(400, "Invalid agent identity request");
    }
}
