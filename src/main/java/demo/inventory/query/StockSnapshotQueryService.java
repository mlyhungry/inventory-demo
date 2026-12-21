package demo.inventory.query;

import com.mm.fruits.agent.core.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** 查询与显示快照共用一致性读事务；未发布的引用由 TTL 自动清理。 */
@Service
public class StockSnapshotQueryService {
    private final AgentQueryEngine queries;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate readTransaction;
    private final String projectId;

    public StockSnapshotQueryService(AgentQueryEngine queries, NamedParameterJdbcTemplate jdbc,
                                     PlatformTransactionManager manager,
                                     @Value("${inventory.agent.project-id}") String projectId) {
        this.queries = queries;
        this.jdbc = jdbc;
        this.projectId = projectId;
        this.readTransaction = new TransactionTemplate(manager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public Bundle query(AgentPrincipal principal, String authorizationVersion,
                        Integer maxAvailable, List<Long> withinIds) {
        return readTransaction.execute(status -> queryInSnapshot(principal, authorizationVersion, maxAvailable, withinIds));
    }

    private Bundle queryInSnapshot(AgentPrincipal principal, String authorizationVersion,
                                   Integer maxAvailable, List<Long> withinIds) {
        List<AgentQuerySpec.Filter> filters = new ArrayList<>();
        filters.add(new AgentQuerySpec.Filter("low", "eq", true));
        if (maxAvailable != null) filters.add(new AgentQuerySpec.Filter("available", "lte", maxAvailable));
        if (withinIds != null) filters.add(new AgentQuerySpec.Filter("stockId", "in", withinIds));
        var spec = new AgentQuerySpec("stock", filters, List.of("stockId", "available", "suggested"),
                List.of(), List.of(new AgentQuerySpec.Sort("stockId", "asc")), 1, 100);
        AgentQueryWithReferences query = queries.queryWithReferences(principal, spec,
                AgentReferenceMode.EXACT_ROWS, authorizationVersion);
        List<Long> ids = query.result().rows().stream().map(row -> (Long) row.get("stockId")).toList();
        if (ids.isEmpty()) return new Bundle(query, List.of());
        var params = new MapSqlParameterSource("project", projectId)
                .addValue("user", principal.subjectId()).addValue("roles", principal.roles())
                .addValue("ids", ids);
        List<Snapshot> snapshots = jdbc.query("""
                SELECT s.stock_id, s.warehouse_code, s.sku, s.version,
                       s.on_hand - s.reserved AS available,
                       s.target_qty - (s.on_hand - s.reserved) AS suggested
                FROM inv_stock s WHERE s.project_id = :project AND s.stock_id IN (:ids)
                AND s.enabled = TRUE
                AND EXISTS (SELECT 1 FROM inv_grant g WHERE g.project_id = s.project_id
                    AND g.user_id = :user AND g.warehouse_code = s.warehouse_code
                    AND g.active = TRUE AND g.role_name IN (:roles))
                ORDER BY s.stock_id ASC
                """, params, (rs, n) -> new Snapshot(rs.getLong("stock_id"), rs.getString("warehouse_code"),
                rs.getString("sku"), rs.getLong("version"), rs.getInt("available"), rs.getInt("suggested")));
        if (snapshots.size() != ids.size()) throw new AgentQueryException("库存显示快照不完整，请重新查询");
        for (int i = 0; i < ids.size(); i++) {
            if (snapshots.get(i).stockId() != ids.get(i)
                    || snapshots.get(i).available() != (int) query.result().rows().get(i).get("available")
                    || snapshots.get(i).suggested() != (int) query.result().rows().get(i).get("suggested")) {
                throw new AgentQueryException("库存显示快照发生变化，请重新查询");
            }
        }
        return new Bundle(query, snapshots);
    }

    public record Snapshot(long stockId, String warehouse, String sku, long version,
                           int available, int suggested) { }
    public record Bundle(AgentQueryWithReferences query, List<Snapshot> snapshots) { }
}
