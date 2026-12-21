package demo.inventory.query;

import com.mm.fruits.agent.core.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 固定 SQL 投影；核心计划只决定白名单筛选值，不提供表名或 SQL 片段。 */
@Repository
public class StockQueryDataSource implements AgentQueryDataSource {
    private static final Set<String> ROLES = Set.of("stock_planner", "stock_viewer");
    private final NamedParameterJdbcTemplate jdbc;
    private final String projectId;

    public StockQueryDataSource(NamedParameterJdbcTemplate jdbc,
                                @Value("${inventory.agent.project-id}") String projectId) {
        this.jdbc = jdbc;
        this.projectId = projectId;
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AgentQueryResult execute(AgentPrincipal principal, AgentQueryPlan plan) {
        if (principal == null || !projectId.equals(principal.projectId()) || principal.roles().isEmpty()
                || principal.roles().stream().noneMatch(ROLES::contains) || !"stock".equals(plan.source())
                || !plan.groupBy().equals(List.of("stockId", "available", "suggested"))
                || !plan.metrics().isEmpty() || !plan.having().isEmpty()
                || !plan.orderBy().equals(List.of(new AgentQueryPlan.Sort("stockId", "asc")))) {
            throw new AgentQueryException("库存查询计划不受支持");
        }
        Integer maxAvailable = null;
        List<Long> ids = null;
        boolean low = false;
        for (AgentQueryPlan.Filter filter : plan.filters()) {
            if ("low".equals(filter.field()) && "eq".equals(filter.operation()) && Boolean.TRUE.equals(filter.value()) && !low) {
                low = true;
            } else if ("available".equals(filter.field()) && "lte".equals(filter.operation())
                    && filter.value() instanceof Long value && value >= 0 && value <= Integer.MAX_VALUE
                    && maxAvailable == null) {
                maxAvailable = value.intValue();
            } else if ("stockId".equals(filter.field()) && "in".equals(filter.operation())
                    && filter.value() instanceof List<?> list && ids == null && !list.isEmpty()
                    && list.stream().allMatch(item -> item instanceof Long)) {
                ids = list.stream().map(item -> (Long) item).toList();
            } else {
                throw new AgentQueryException("库存筛选条件不受支持");
            }
        }
        if (!low) throw new AgentQueryException("库存查询必须限定低库存");
        var params = new MapSqlParameterSource("project", projectId)
                .addValue("user", principal.subjectId())
                .addValue("roles", principal.roles().stream().filter(ROLES::contains).toList())
                .addValue("limit", plan.size()).addValue("offset", plan.offset());
        StringBuilder where = new StringBuilder("""
                FROM inv_stock s WHERE s.project_id = :project AND s.enabled = TRUE
                AND s.on_hand - s.reserved < s.safety_qty
                AND EXISTS (SELECT 1 FROM inv_grant g WHERE g.project_id = s.project_id
                    AND g.user_id = :user AND g.warehouse_code = s.warehouse_code
                    AND g.active = TRUE AND g.role_name IN (:roles))
                """);
        if (maxAvailable != null) {
            where.append(" AND s.on_hand - s.reserved <= :maxAvailable");
            params.addValue("maxAvailable", maxAvailable);
        }
        if (ids != null) {
            where.append(" AND s.stock_id IN (:ids)");
            params.addValue("ids", ids);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) " + where, params, Long.class);
        if (total == null) throw new IllegalStateException("库存计数失败");
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT s.stock_id, s.on_hand - s.reserved AS available,
                       s.target_qty - (s.on_hand - s.reserved) AS suggested
                """ + where + " ORDER BY s.stock_id ASC LIMIT :limit OFFSET :offset", params, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("stockId", rs.getLong("stock_id"));
            row.put("available", rs.getInt("available"));
            row.put("suggested", rs.getInt("suggested"));
            return row;
        });
        return new AgentQueryResult(rows, total);
    }
}
