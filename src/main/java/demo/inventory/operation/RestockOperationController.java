package demo.inventory.operation;

import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

/** 只有此处的显式用户请求可以确认；模型工具不暴露确认入口。 */
@RestController
@RequestMapping("/agent/actions/operations")
public class RestockOperationController {
    private final RestockOperationService operations;

    public RestockOperationController(RestockOperationService operations) {
        this.operations = operations;
    }

    @PostMapping
    public RestockOperationService.View preview(JwtAuthenticationToken user, @RequestBody PreviewRequest request) {
        return operations.preview(user.getToken().getSubject(), request.sessionId(), request.clientMessageId(),
                request.resultVersion(), request.referenceToken());
    }

    @GetMapping("/{operationId}")
    public RestockOperationService.View get(JwtAuthenticationToken user, @PathVariable String operationId) {
        return operations.get(user.getToken().getSubject(), operationId);
    }

    @PostMapping("/{operationId}/confirm")
    public RestockOperationService.View confirm(JwtAuthenticationToken user, @PathVariable String operationId) {
        return operations.confirm(user.getToken().getSubject(), operationId);
    }

    @PostMapping("/{operationId}/cancel")
    public RestockOperationService.View cancel(JwtAuthenticationToken user, @PathVariable String operationId) {
        return operations.cancel(user.getToken().getSubject(), operationId);
    }

    public record PreviewRequest(String sessionId, String clientMessageId, long resultVersion, String referenceToken) { }
}
