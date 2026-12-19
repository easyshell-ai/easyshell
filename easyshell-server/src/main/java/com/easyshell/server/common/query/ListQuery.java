package com.easyshell.server.common.query;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;

/** Column expressions come exclusively from each listing's static projection. */
public record ListQuery(String where, String order, Map<String, Object> values) {
    public static final ListQuery EMPTY = new ListQuery("", "", Map.of());

    public static ListQuery of(Map<String, String> params, Map<String, String> fields, Map<String, String> dates) {
        return of(params, fields, dates, Set.of());
    }

    public static ListQuery of(Map<String, String> params, Map<String, String> fields, Map<String, String> dates,
                               Set<String> exact) {
        var values = new LinkedHashMap<String, Object>();
        var where = new StringBuilder();
        Function<Object, String> bind = value -> {
            String key = "columnValue" + values.size();
            values.put(key, value);
            return ":" + key;
        };
        String order = "";
        for (var entry : params.entrySet()) {
            if (!entry.getKey().startsWith("grid.")) continue;
            String key = entry.getKey().substring(5);
            String value = entry.getValue().strip();
            if (value.isEmpty()) continue;
            if (value.length() > 256) throw invalid();
            if (key.equals("sort")) {
                boolean desc = value.startsWith("-");
                String name = desc ? value.substring(1) : value;
                String field = fields.getOrDefault(name, dates.get(name));
                if (field == null) throw invalid();
                order = field + (desc ? " DESC," : " ASC,");
            } else if (key.equals("search")) {
                String arg = bind.apply(value);
                var terms = new ArrayList<String>();
                for (String column : fields.values()) terms.add(contains(column, arg));
                if (terms.isEmpty()) throw invalid();
                where.append(" AND (").append(String.join(" OR ", terms)).append(")");
            } else if (key.endsWith(".from") || key.endsWith(".to")) {
                String column = dates.get(key.substring(0, key.lastIndexOf('.')));
                if (column == null) throw invalid();
                where.append(" AND ").append(column).append(key.endsWith(".from") ? ">=" : "<")
                        .append(bind.apply(StorageTime.parse(value)));
            } else {
                String field = fields.get(key);
                if (field == null) throw invalid();
                String arg = bind.apply(value);
                where.append(" AND ").append(exact.contains(key)
                        ? "LOWER(CONCAT(''," + field + "))=LOWER(" + arg + ")" : contains(field, arg));
            }
        }
        return new ListQuery(where.toString(), order, Map.copyOf(values));
    }

    private static String contains(String column, String arg) {
        return "LOCATE(LOWER(" + arg + "),LOWER(CONCAT(''," + column + ")))>0";
    }

    private static BusinessException invalid() { return BusinessException.coded(400, "INVALID_ARGUMENT"); }

    public String positional(List<Object> args) {
        var parsed = NamedParameterUtils.parseSqlStatement(where);
        var source = new MapSqlParameterSource(values);
        java.util.Collections.addAll(args, NamedParameterUtils.buildValueArray(parsed, source, null));
        return NamedParameterUtils.substituteNamedParameters(parsed, source);
    }
}
