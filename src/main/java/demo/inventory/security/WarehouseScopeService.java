package demo.inventory.security;

import com.mm.fruits.agent.core.AgentPrincipal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** JWT 仅证明本人身份，当前角色与仓库权限每次从业务库读取。 */
@Service
public class WarehouseScopeService {
    private final JdbcTemplate jdbc;
    private final String projectId;

    public WarehouseScopeService(JdbcTemplate jdbc, @Value("${inventory.agent.project-id}") String projectId) {
        this.jdbc = jdbc;
        this.projectId = projectId;
    }

    public Scope current(String subjectId, String requestId, String sessionId) {
        return read(subjectId, requestId, sessionId, false);
    }

    public Scope currentForUpdate(String subjectId, String requestId, String sessionId) {
        return read(subjectId, requestId, sessionId, true);
    }

    private Scope read(String subjectId, String requestId, String sessionId, boolean lock) {
        if (subjectId == null || subjectId.isBlank()) throw new AccessDeniedException("缺少用户身份");
        List<Grant> grants = jdbc.query("""
                SELECT warehouse_code, role_name, auth_version FROM inv_grant
                WHERE project_id = ? AND user_id = ? AND active = TRUE
                ORDER BY warehouse_code, role_name
                """ + (lock ? " FOR UPDATE" : ""),
                (rs, n) -> new Grant(rs.getString(1), rs.getString(2), rs.getLong(3)), projectId, subjectId);
        if (grants.isEmpty()) throw new AccessDeniedException("当前用户无仓库授权");
        Set<String> roles = new TreeSet<>();
        StringBuilder canonical = new StringBuilder();
        for (Grant grant : grants) {
            roles.add(grant.role());
            canonical.append(grant.warehouse()).append('\u001f').append(grant.role())
                    .append('\u001f').append(grant.version()).append('\n');
        }
        return new Scope(new AgentPrincipal(projectId, subjectId, roles, requestId, sessionId),
                digest(canonical.toString()), List.copyOf(grants));
    }

    private String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256", ex);
        }
    }

    public record Grant(String warehouse, String role, long version) { }
    public record Scope(AgentPrincipal principal, String authorizationVersion, List<Grant> grants) { }
}
