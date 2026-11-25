package com.github.nekolr.peashooter.exception;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * 业务异常：异常信息面向调用方/前端可读，由全局异常处理器按指定 HTTP 状态码透出（默认 400）
 */
@Getter
public class BusinessException extends RuntimeException {

    private final HttpStatus status;

    public BusinessException(String message) {
        this(HttpStatus.BAD_REQUEST, message);
    }

    public BusinessException(HttpStatus status, String message) {
        super(message);
        this.status = status != null ? status : HttpStatus.BAD_REQUEST;
    }

    public BusinessException(String message, Throwable cause) {
        this(HttpStatus.BAD_REQUEST, message, cause);
    }

    public BusinessException(HttpStatus status, String message, Throwable cause) {
        super(message, cause);
        this.status = status != null ? status : HttpStatus.BAD_REQUEST;
    }

}
