package com.github.nekolr.peashooter.exception;

import com.github.nekolr.peashooter.dto.JsonBean;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static com.github.nekolr.peashooter.constant.Peashooter.NEWZNAB_API_PATH;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 判断是否为 Newznab/Torznab 接口请求（这类客户端要求 XML 错误响应）
     */
    private static boolean isNewznabRequest(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri != null && uri.startsWith(NEWZNAB_API_PATH);
    }

    /**
     * 向 Newznab/Torznab 客户端返回 XML 错误
     */
    private static void sendNewznabXmlError(HttpServletResponse response, HttpStatus status, int code, String description) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_XML_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("<error code=\"" + code + "\" description=\"" + description + "\"/>");
    }

    /**
     * 处理业务异常，按异常自身携带的状态码（默认 400，上游集成失败为 502）向调用方透出可读提示
     */
    @ExceptionHandler(value = BusinessException.class)
    public JsonBean<Void> handleBusinessException(BusinessException e, HttpServletRequest request, HttpServletResponse response) {
        HttpStatus status = e.getStatus();
        log.warn("业务异常 ({}): {}", status.value(), e.getMessage());
        if (isNewznabRequest(request)) {
            try {
                int code = status.is5xxServerError() ? 900 : 201;
                String desc = status.is5xxServerError() ? "Upstream service error" : "Incorrect parameter";
                sendNewznabXmlError(response, status, code, desc);
            } catch (IOException ignored) {
            }
            return null;
        }
        response.setStatus(status.value());
        return JsonBean.fail(e.getMessage());
    }

    /**
     * 处理参数校验异常，返回 400 语义并向调用方透出可读提示
     */
    @ExceptionHandler(value = {IllegalArgumentException.class, MethodArgumentNotValidException.class})
    public JsonBean<Void> handleBadRequest(Exception e, HttpServletRequest request, HttpServletResponse response) {
        String msg = e instanceof MethodArgumentNotValidException
                ? "请求参数校验失败"
                : e.getMessage();
        log.warn("请求参数错误: {}", msg);
        if (isNewznabRequest(request)) {
            try {
                sendNewznabXmlError(response, HttpStatus.BAD_REQUEST, 201, "Incorrect parameter");
            } catch (IOException ignored) {
            }
            return null;
        }
        response.setStatus(HttpStatus.BAD_REQUEST.value());
        return JsonBean.fail(msg);
    }

    /**
     * 处理所有未知异常，返回 500 语义，不向前端透出内部异常信息
     */
    @ExceptionHandler(value = Exception.class)
    public JsonBean<Void> handleException(Exception e, HttpServletRequest request, HttpServletResponse response) {
        log.error("出现未知异常", e);
        if (isNewznabRequest(request)) {
            try {
                sendNewznabXmlError(response, HttpStatus.INTERNAL_SERVER_ERROR, 900, "Internal server error");
            } catch (IOException ignored) {
            }
            return null;
        }
        response.setStatus(HttpStatus.INTERNAL_SERVER_ERROR.value());
        return JsonBean.fail("服务器内部错误");
    }

}
