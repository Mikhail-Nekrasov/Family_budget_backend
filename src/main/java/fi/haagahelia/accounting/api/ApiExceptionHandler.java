package fi.haagahelia.accounting.api;
import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

import fi.haagahelia.accounting.api.dto.ApiError;
import fi.haagahelia.accounting.api.dto.EntryVersionConflict;
import fi.haagahelia.accounting.service.EntryVersionConflictException;
import fi.haagahelia.accounting.service.DeletedSyncDependencyException;

@RestControllerAdvice(basePackages = "fi.haagahelia.accounting.api")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionHandler {

    @ExceptionHandler(DeletedSyncDependencyException.class)
    public ResponseEntity<Map<String, Object>> handleDeletedDependency(DeletedSyncDependencyException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of(
            "status", exception.getStatusCode().value(),
            "code", "SYNC_DEPENDENCY_DELETED",
            "message", exception.getReason(),
            "dependency", exception.getDependency()
        ));
    }

    @ExceptionHandler(fi.haagahelia.accounting.service.GroupVersionConflictException.class)
    public ResponseEntity<Map<String, Object>> handleGroupVersionConflict(
            fi.haagahelia.accounting.service.GroupVersionConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
            "status", 409, "code", "GROUP_VERSION_CONFLICT", "message", exception.getReason(),
            "serverVersion", exception.getServerVersion(), "serverDeleted", exception.isServerDeleted()));
    }

    @ExceptionHandler(EntryVersionConflictException.class)
    public ResponseEntity<EntryVersionConflict> handleEntryVersionConflict(
            EntryVersionConflictException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new EntryVersionConflict(
            HttpStatus.CONFLICT.value(), "ENTRY_VERSION_CONFLICT",
            exception.getReason(), exception.getServerEntry()
        ));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> handleResponseStatus(
            ResponseStatusException exception) {

        int status = exception.getStatusCode().value();
        String message = exception.getReason() != null
            ? exception.getReason()
            : "Request failed";

        return ResponseEntity
            .status(exception.getStatusCode())
            .body(new ApiError(status, message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleInvalidBody(
            HttpMessageNotReadableException exception) {

        return ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .body(new ApiError(
                400,
                "Invalid request body"
            ));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleInvalidParameter(
            MethodArgumentTypeMismatchException exception) {

        return ResponseEntity
            .status(HttpStatus.BAD_REQUEST)
            .body(new ApiError(
                400,
                "Invalid value for parameter: " + exception.getName()
            ));
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> handleOptimisticLockingConflict(
            OptimisticLockingFailureException exception) {

        return ResponseEntity
            .status(HttpStatus.CONFLICT)
            .body(new ApiError(
                409,
                "The account was updated by another request. "
                    + "Refresh the data and try again."
            ));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiError> handleDataIntegrityConflict(
            DataIntegrityViolationException exception) {

        return ResponseEntity
            .status(HttpStatus.CONFLICT)
            .body(new ApiError(
                409,
                "The operation conflicts with existing data"
            ));
    }
}