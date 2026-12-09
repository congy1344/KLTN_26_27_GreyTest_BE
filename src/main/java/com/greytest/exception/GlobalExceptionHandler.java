package com.greytest.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.greytest.dto.ErrorResponse;
import com.greytest.service.agent.LlmResponseException;
import com.greytest.service.LlmBatchExecutor;
import com.greytest.service.generation.GenerationConflictException;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleStatus(org.springframework.web.server.ResponseStatusException e) {
        String code = e.getStatusCode().value() == 409 ? "CONFLICT" : "REQUEST_ERROR";
        return ResponseEntity.status(e.getStatusCode())
                .body(new ErrorResponse(code, e.getReason() == null ? "Request failed" : e.getReason()));
    }

    @ExceptionHandler(GenerationConflictException.class)
    public ResponseEntity<ErrorResponse> handleGenerationConflict(GenerationConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse("GENERATION_CONFLICT", e.getMessage()));
    }

    @ExceptionHandler(LlmBatchExecutor.BatchExecutionException.class)
    public ResponseEntity<ErrorResponse> handleBatchFailure(LlmBatchExecutor.BatchExecutionException e) {
        // Batch có thể lồng nhiều lớp (batch cha bọc batch con); bóc đến lỗi nghiệp vụ gốc.
        RuntimeException cause = e;
        while (cause instanceof LlmBatchExecutor.BatchExecutionException) cause = LlmBatchExecutor.originalFailure(cause);
        if (cause instanceof GenerationConflictException conflict) return handleGenerationConflict(conflict);
        if (cause instanceof LlmResponseException provider) return handleLlmResponse(provider);
        if (cause instanceof UsageQuotaExceededException quota) return handleUsageQuotaExceeded(quota);
        return handleAll(e);
    }

    @ExceptionHandler(ProjectNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(ProjectNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse("NOT_FOUND", e.getMessage()));
    }

    @ExceptionHandler(InvalidProjectSourceException.class)
    public ResponseEntity<ErrorResponse> handleInvalidSource(InvalidProjectSourceException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("INVALID_SOURCE", e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(err -> err.getDefaultMessage())
                .orElse("Dữ liệu không hợp lệ");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("VALIDATION_ERROR", message));
    }

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<ErrorResponse> handleAuth(AuthException e) {
        return ResponseEntity.status(e.getStatus())
                .body(new ErrorResponse(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException e) {
        if ("Authorization".equalsIgnoreCase(e.getHeaderName())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ErrorResponse("AUTH_ERROR", "Token đăng nhập là bắt buộc"));
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", "Thiếu header bắt buộc: " + e.getHeaderName()));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ErrorResponse> handleNoResource(Exception e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse("NOT_FOUND", "Endpoint không tồn tại"));
    }

    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", "Tham số '" + e.getName() + "' không hợp lệ"));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ErrorResponse> handleSecurity(SecurityException e) {
        log.warn("Cảnh báo vi phạm bảo mật: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new ErrorResponse("FORBIDDEN", "Truy cập bị từ chối vì lý do bảo mật"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", sanitizeErrorMessage(e.getMessage())));
    }

    private static String sanitizeErrorMessage(String msg) {
        if (msg == null) return "";
        return msg.replaceAll("(?i)(\\b[a-z]:[/\\\\][^,;\"'<>\r\n]+|/(?:app|var|opt|tmp|home|storage)[^,;\"'<>\r\n]+)", "[REDACTED_PATH]");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleFileTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new ErrorResponse("FILE_TOO_LARGE", "File upload vượt quá giới hạn cho phép"));
    }

    @ExceptionHandler(InvalidProjectStatusException.class)
    public ResponseEntity<ErrorResponse> handleInvalidStatus(InvalidProjectStatusException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse("INVALID_STATUS", e.getMessage()));
    }

    @ExceptionHandler(GenerationInProgressException.class)
    public ResponseEntity<ErrorResponse> handleGenerationInProgress(GenerationInProgressException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse("GENERATION_IN_PROGRESS", e.getMessage()));
    }

    @ExceptionHandler(SourceAnalysisException.class)
    public ResponseEntity<ErrorResponse> handleSourceAnalysis(SourceAnalysisException e) {
        log.warn("Không thể phân tích source: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new ErrorResponse("ANALYSIS_ERROR", e.getMessage()));
    }

    @ExceptionHandler(LlmResponseException.class)
    public ResponseEntity<ErrorResponse> handleLlmResponse(LlmResponseException e) {
        log.warn("LLM call failed: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(new ErrorResponse("LLM_ERROR", e.getMessage()));
    }

    @ExceptionHandler(UsageQuotaExceededException.class)
    public ResponseEntity<ErrorResponse> handleUsageQuotaExceeded(UsageQuotaExceededException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(new ErrorResponse("USAGE_QUOTA_EXCEEDED", e.getMessage()));
    }

    @ExceptionHandler(StorageException.class)
    public ResponseEntity<ErrorResponse> handleStorage(StorageException e) {
        log.error("Lỗi lưu trữ file", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("STORAGE_ERROR", "Có lỗi khi xử lý file source"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleAll(Exception e) {
        log.error("Lỗi không mong đợi", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("INTERNAL_ERROR", "Có lỗi xảy ra"));
    }
}
