package com.platform.almbackend.imports;

import org.springframework.http.HttpStatus;

/** 공용 예외에 없는 상태(413·422)로 답해야 하는 거부 — 본문은 플랫폼 계약 {@code {"error"}} 그대로다 */
class ImportRejectedException extends RuntimeException {
    private final HttpStatus status;

    ImportRejectedException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    HttpStatus status() { return status; }
}
