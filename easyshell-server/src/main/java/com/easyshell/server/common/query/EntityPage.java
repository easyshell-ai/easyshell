package com.easyshell.server.common.query;

import com.easyshell.server.common.exception.BusinessException;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.util.LinkedHashMap;
import java.util.Map;

/** A fixed SQL projection with one shared scope for page content and totals. */
public final class EntityPage<T> {
    private final Class<T> type;
    private final StringBuilder scope;
    private final Map<String, Object> parameters = new LinkedHashMap<>();

    public EntityPage(Class<T> type, String from) {
        this.type = type;
        this.scope = new StringBuilder(" FROM ").append(from).append(" WHERE 1=1");
    }

    public EntityPage<T> filter(String expression, String key, Object value) {
        if (value != null && !(value instanceof String text && text.isBlank())) {
            scope.append(" AND (").append(expression).append(')');
            parameters.put(key, value instanceof String text ? text.strip() : value);
        }
        return this;
    }

    @SuppressWarnings("unchecked")
    public Page<T> read(EntityManager em, Pageable page, ListQuery grid, String defaultOrder) {
        if (page.getOffset() > Integer.MAX_VALUE) throw BusinessException.coded(400, "INVALID_ARGUMENT");
        String selection = scope.toString() + grid.where();
        String order = grid.order().isEmpty() ? defaultOrder : grid.order();
        var count = em.createNativeQuery("SELECT COUNT(*)" + selection);
        var data = em.createNativeQuery("SELECT r.*" + selection + " ORDER BY " + order + "r.id DESC", type);
        parameters.putAll(grid.values());
        parameters.forEach((key, value) -> { count.setParameter(key, value); data.setParameter(key, value); });
        long total = ((Number) count.getSingleResult()).longValue();
        var rows = data.setFirstResult((int) page.getOffset()).setMaxResults(page.getPageSize()).getResultList();
        return new PageImpl<>(rows, page, total);
    }
}
