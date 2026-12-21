package demo.inventory.operation;

import com.mm.fruits.agent.core.AgentQueryException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 客户端只接收可公开的固定错误；内部异常由服务端记录。 */
@RestControllerAdvice(assignableTypes = {RestockOperationController.class,
        demo.inventory.agent.InventoryChatController.class})
public class OperationErrorAdvice {
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ErrorBody> denied(AccessDeniedException exception) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new ErrorBody("FORBIDDEN", "当前无权操作"));
    }

    @ExceptionHandler(AgentQueryException.class)
    ResponseEntity<ErrorBody> invalid(AgentQueryException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorBody("INVALID_OPERATION", exception.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unavailable(Exception exception) {
        org.slf4j.LoggerFactory.getLogger(OperationErrorAdvice.class).error("补货操作不可用", exception);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorBody("RESULT_UNKNOWN", "操作结果待核对，请用原操作号查询"));
    }

    public record ErrorBody(String code, String message) { }
}
