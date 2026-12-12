package io.knowledgebot;

import org.springframework.http.HttpStatus;

final class ApiProblem extends RuntimeException {
    private final HttpStatus status;

    ApiProblem(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    HttpStatus status() {
        return status;
    }
}
