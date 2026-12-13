package io.knowledgebot;

import org.springframework.http.HttpStatus;

final class ApiProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    ApiProblem(HttpStatus status, String message) {
        this(status, message, null);
    }

    ApiProblem(HttpStatus status, String message, String code) {
        super(message);
        this.status = status;
        this.code = code;
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }
}
