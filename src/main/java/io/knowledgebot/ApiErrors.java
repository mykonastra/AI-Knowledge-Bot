package io.knowledgebot;

import java.io.IOException;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice
class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiProblem.class)
    ResponseEntity<Map<String, String>> problem(ApiProblem exception) {
        return response(exception.status(), exception.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class, MissingServletRequestParameterException.class,
            MissingServletRequestPartException.class})
    ResponseEntity<Map<String, String>> invalidRequest(Exception exception) {
        return response(HttpStatus.BAD_REQUEST, "请求参数有误，请检查问题、文档范围或检索模式。");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, String>> tooLarge() {
        return response(HttpStatus.PAYLOAD_TOO_LARGE, "单份文档最多 6 MiB。");
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void closedStream() {
        // A closed client connection cannot accept an error body.
    }

    @ExceptionHandler({RuntimeException.class, IOException.class})
    ResponseEntity<Map<String, String>> unavailable(Exception exception) {
        LOG.warn("Request could not be completed ({})", exception.getClass().getSimpleName());
        return response(HttpStatus.SERVICE_UNAVAILABLE, "知识库服务暂时不可用，请稍后重试。");
    }

    private ResponseEntity<Map<String, String>> response(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", message));
    }
}
