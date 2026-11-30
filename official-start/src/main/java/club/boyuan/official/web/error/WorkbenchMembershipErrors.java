package club.boyuan.official.web.error;

import club.boyuan.official.domain.organization.error.WorkbenchMembershipException;
import club.boyuan.official.web.organization.WorkbenchAccessController;
import club.boyuan.official.web.organization.WorkbenchDirectoryController;

import club.boyuan.official.common.dto.ResponseMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Order(0)
@RestControllerAdvice(assignableTypes = {WorkbenchAccessController.class, WorkbenchDirectoryController.class})
class WorkbenchMembershipErrors {
    private static final Logger log = LoggerFactory.getLogger(WorkbenchMembershipErrors.class);

    @ExceptionHandler(WorkbenchMembershipException.class)
    ResponseEntity<ResponseMessage<Void>> fail(WorkbenchMembershipException error) {
        HttpStatus status = switch (error.reason()) {
            case INVALID_INPUT -> HttpStatus.BAD_REQUEST;
            case LOGIN_EXPIRED -> HttpStatus.UNAUTHORIZED;
            case MANAGER_REQUIRED -> HttpStatus.FORBIDDEN;
            case ACCOUNT_MISSING -> HttpStatus.NOT_FOUND;
            case ACCOUNT_DISABLED -> HttpStatus.CONFLICT;
            case ROLE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return ResponseEntity.status(status).body(ResponseMessage.error(status.value(), error.getMessage()));
    }

    @ExceptionHandler({CannotCreateTransactionException.class, TransientDataAccessException.class, DataAccessResourceFailureException.class})
    ResponseEntity<ResponseMessage<Void>> unavailable(RuntimeException error) {
        log.warn("成员数据源暂不可用", error);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ResponseMessage.error(503, "成员状态暂时无法确认"));
    }
}
