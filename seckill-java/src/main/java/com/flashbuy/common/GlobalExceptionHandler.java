package com.flashbuy.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常兜底：任何未捕获异常都转成统一响应体，绝不把堆栈暴露给前端。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(Exception.class)
    public ApiResult<Void> handle(Exception e) {
        log.error("[UNCAUGHT] {}", e.getMessage(), e);
        return ApiResult.fail(ResultCode.SYSTEM_ERROR);
    }
}
