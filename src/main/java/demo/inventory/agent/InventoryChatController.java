package demo.inventory.agent;

import com.mm.fruits.agent.core.AgentModelProvider;
import demo.inventory.memory.InventoryResultSessionService;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/agent")
public class InventoryChatController {
    private final InventoryChatService chats;
    private final InventoryResultSessionService sessions;
    private final AgentModelProvider model;

    public InventoryChatController(InventoryChatService chats, InventoryResultSessionService sessions,
                                   AgentModelProvider model) {
        this.chats = chats;
        this.sessions = sessions;
        this.model = model;
    }

    @PostMapping("/sessions")
    public SessionCreated create(JwtAuthenticationToken user) {
        return new SessionCreated(sessions.createSession(user.getToken().getSubject()));
    }

    @GetMapping("/sessions")
    public List<String> list(JwtAuthenticationToken user) {
        return sessions.listSessions(user.getToken().getSubject());
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public List<InventoryResultSessionService.QueryReply> history(JwtAuthenticationToken user,
                                                                     @PathVariable String sessionId) {
        return sessions.history(user.getToken().getSubject(), sessionId);
    }

    @DeleteMapping("/sessions/{sessionId}")
    public void delete(JwtAuthenticationToken user, @PathVariable String sessionId) {
        sessions.deleteSession(user.getToken().getSubject(), sessionId);
    }

    @PostMapping("/chat")
    public InventoryChatService.Reply chat(JwtAuthenticationToken user,
                                            @RequestBody InventoryChatService.Input input) {
        return chats.chat(user.getToken().getSubject(), input, model);
    }

    @PostMapping("/chat/{clientMessageId}/cancel")
    public InventoryChatService.CancelReply cancel(JwtAuthenticationToken user,
            @PathVariable String clientMessageId, @RequestBody CancelRequest request) {
        return chats.cancel(user.getToken().getSubject(), request.sessionId(), clientMessageId);
    }

    public record SessionCreated(String sessionId) { }
    public record CancelRequest(String sessionId) { }
}
