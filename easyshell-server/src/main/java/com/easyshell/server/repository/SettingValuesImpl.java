package com.easyshell.server.repository;

import com.easyshell.server.model.entity.SystemConfig;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Project the requested key using the same database equality as scalar reads and saves. */
@RequiredArgsConstructor
public class SettingValuesImpl implements SettingValues {
    private final EntityManager entityManager;

    @Override
    public Map<String, String> valuesFor(Set<String> keys) {
        if (keys.isEmpty()) return Map.of();
        var names = keys.stream().sorted().toList();
        var builder = entityManager.getCriteriaBuilder();
        var query = builder.createTupleQuery();
        var config = query.from(SystemConfig.class);
        var key = config.<String>get("configKey");
        var ordinal = builder.<String, Integer>selectCase(key);
        for (int i = 0; i < names.size(); i++) ordinal.when(names.get(i), i);
        query.select(builder.tuple(ordinal.otherwise(-1), config.get("configValue"))).where(key.in(names));
        var result = new HashMap<String, String>();
        for (var row : entityManager.createQuery(query).getResultList()) {
            var value = row.get(1, String.class);
            if (value != null) result.put(names.get(row.get(0, Integer.class)), value);
        }
        return Map.copyOf(result);
    }
}
