package com.easyshell.server.config;

import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowDispatchApprovalBinding;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import db.support.FinalSchemaContract;
import jakarta.persistence.Column;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.UniqueConstraint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Check workflow schema consistency at startup (design §5.4, C-16).
 *
 * <p>Hibernate ddl-auto manages legacy tables and Flyway manages workflow tables.
 * {@link WorkflowSchemaFilterProvider} keeps their scopes separate. Applying
 * migrations does not guarantee that the resulting schema matches JPA entities;
 * without a check, a missing column may first surface during a production query.</p>
 *
 * <p>After context refresh, compare mapped columns, nullability, VARCHAR lengths,
 * primary keys, unique keys, and indexes against database metadata. Fail startup
 * on any mismatch instead of serving requests with a divergent schema.</p>
 *
 * <p>The check covers Flyway-managed workflow, resource identity, and session JPA
 * tables, plus the shared JDBC draft, receipt and approval contract. ddl-auto still
 * covers legacy tables. Do not compare raw SQL type names:
 * the same MEDIUMTEXT column in MySQL may be reported as CHARACTER VARYING by H2
 * in MySQL mode. Full Hibernate type validation is deferred to the M2 baseline.</p>
 */
@Slf4j
@Component
@org.springframework.context.annotation.Profile("!workspace-final")
public class WorkflowSchemaConsistencyChecker implements ApplicationRunner {

    /** Flyway-managed JPA entities in validation order. Keep the historical field name for the inventory check. */
    private static final List<Class<?>> WORKFLOW_ENTITIES = List.of(
            Workflow.class, WorkflowVersion.class, WorkflowRun.class,
            WorkflowNodeRun.class, WorkflowApproval.class, WorkflowDispatchApprovalBinding.class,
            com.easyshell.server.model.entity.DispatchConfirmation.class,
            com.easyshell.server.ai.resource.ResourceAgent.class,
            com.easyshell.server.ai.model.entity.AiChatSession.class,
            com.easyshell.server.ai.model.entity.AiChatMessage.class);

    private final DataSource dataSource;

    /** Tests that do not exercise the schema, such as repository-only slices, may disable this check. */
    private final boolean enabled;

    @Autowired
    public WorkflowSchemaConsistencyChecker(
            DataSource dataSource,
            @Value("${easyshell.workflow.schema-check.enabled:true}") boolean enabled) {
        this.dataSource = dataSource;
        this.enabled = enabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            log.warn("工作流 schema 一致性校验已被关闭（easyshell.workflow.schema-check.enabled=false），"
                    + "实体与 Flyway DDL 的漂移将不会被发现");
            return;
        }
        List<String> violations = verify();
        if (!violations.isEmpty()) {
            throw new IllegalStateException("工作流实体与 Flyway DDL 不一致，拒绝启动（fail-fast）：\n - "
                    + String.join("\n - ", violations));
        }
        log.info("工作流 schema 一致性校验通过：{} 张表与 JPA 实体逐字段对齐", WORKFLOW_ENTITIES.size());
    }

    /**
     * Return the detected violations, or an empty list if the schema matches.
     * Tests can call this directly without the Spring startup lifecycle.
     */
    public List<String> verify() {
        List<String> violations = new ArrayList<>();
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            for (Class<?> entity : WORKFLOW_ENTITIES) {
                // Read metadata per table. H2 returns no rows from getIndexInfo or getPrimaryKeys for a "%" table name.
                // Passing the exact table name works for both H2 and MySQL.
                String table = tableName(entity);
                Map<String, ColumnMeta> columns = readColumns(meta, table);
                Map<String, IndexMeta> indexes = readIndexes(meta, table);
                List<String> primaryKey = readPrimaryKeys(meta, table);
                checkEntity(entity, columns, indexes, primaryKey, violations);
            }
            violations.addAll(FinalSchemaContract.verifyBusinessActions(connection));
        } catch (SQLException e) {
            throw new IllegalStateException("工作流 schema 一致性校验失败：无法读取数据库元数据", e);
        }
        return violations;
    }

    private void checkEntity(Class<?> entity,
                             Map<String, ColumnMeta> actualTableColumns,
                             Map<String, IndexMeta> actualIndexes,
                             List<String> actualPkColumns,
                             List<String> violations) {
        String table = tableName(entity);
        if (actualTableColumns.isEmpty()) {
            violations.add(table + "：表不存在（Flyway 迁移未执行？）");
            return;
        }

        Map<String, ExpectedColumn> expected = expectedColumns(entity);
        for (Map.Entry<String, ExpectedColumn> entry : expected.entrySet()) {
            ColumnMeta actual = actualTableColumns.get(entry.getKey().toUpperCase(Locale.ROOT));
            if (actual == null) {
                violations.add(String.format("%s.%s：实体有、DDL 无（迁移脚本漏了该列？）",
                        table, entry.getKey()));
                continue;
            }
            if (entry.getValue().nullable != actual.nullable) {
                violations.add(String.format("%s.%s：可空性不一致（实体 %s / DDL %s）",
                        table, entry.getKey(),
                        entry.getValue().nullable ? "NULL" : "NOT NULL",
                        actual.nullable ? "NULL" : "NOT NULL"));
            }
            if (entry.getValue().length > 0 && actual.size > 0 && entry.getValue().length != actual.size) {
                violations.add(String.format("%s.%s：长度不一致（实体 %d / DDL %d）",
                        table, entry.getKey(), entry.getValue().length, actual.size));
            }
        }
        for (String actualName : actualTableColumns.keySet()) {
            if (!expected.containsKey(actualName.toLowerCase(Locale.ROOT))) {
                violations.add(String.format("%s.%s：DDL 有、实体无（迁移脚本多列或实体漏字段？）",
                        table, actualName));
            }
        }

        List<String> expectedPk = upperCaseColumns(
                primaryKeyColumns(entity).toArray(new String[0]));
        if (actualPkColumns.isEmpty()) {
            violations.add(table + "：DDL 中没有主键");
        } else if (!expectedPk.equals(actualPkColumns)) {
            violations.add(String.format("%s：主键列不一致（实体 %s / DDL %s）",
                    table, expectedPk, actualPkColumns));
        }

        Table tableAnnotation = entity.getAnnotation(Table.class);
        for (UniqueConstraint constraint : tableAnnotation.uniqueConstraints()) {
            List<String> columns = upperCaseColumns(constraint.columnNames());
            IndexMeta index = findIndexByColumns(actualIndexes, columns, true);
            if (index == null) {
                violations.add(String.format("%s：缺少唯一键 %s%s（attempt 抢占/幂等唯一性的兜底）",
                        table, constraint.name(), constraint.columnNames()));
            } else if (!index.unique) {
                violations.add(String.format("%s：%s 存在但不是唯一索引", table, constraint.name()));
            }
        }
        for (Index index : tableAnnotation.indexes()) {
            List<String> columns = upperCaseColumns(index.columnList().split(","));
            if (findIndexByColumns(actualIndexes, columns, false) == null) {
                violations.add(String.format("%s：缺少索引 %s(%s)",
                        table, index.name(), index.columnList()));
            }
        }
    }

    /**
     * Find indexes by their columns rather than their names. H2 can rename the index
     * backing UNIQUE KEY, for example uk_node_run to UK_NODE_RUN_INDEX_E. MySQL keeps
     * the original name. When requiredUnique is true, accept only unique indexes.
     */
    private static IndexMeta findIndexByColumns(Map<String, IndexMeta> indexes,
                                                List<String> expectedColumns,
                                                boolean requiredUnique) {
        for (IndexMeta index : indexes.values()) {
            if (requiredUnique && !index.unique) {
                continue;
            }
            if (upperCaseColumns(index.columns.toArray(new String[0])).equals(expectedColumns)) {
                return index;
            }
        }
        return null;
    }

    private static List<String> upperCaseColumns(String[] columns) {
        List<String> result = new ArrayList<>();
        for (String column : columns) {
            result.add(column.trim().toUpperCase(Locale.ROOT));
        }
        return result;
    }

    private static String tableName(Class<?> entity) {
        Table table = entity.getAnnotation(Table.class);
        if (table == null || table.name().isEmpty()) {
            throw new IllegalStateException("工作流实体缺少 @Table 声明：" + entity.getName());
        }
        return table.name();
    }

    private static List<String> primaryKeyColumns(Class<?> entity) {
        List<String> columns = new ArrayList<>();
        for (Field field : collectFields(entity)) {
            if (field.getAnnotation(Id.class) != null) {
                columns.add(columnName(field));
            }
        }
        return columns;
    }

    private static Map<String, ExpectedColumn> expectedColumns(Class<?> entity) {
        Map<String, ExpectedColumn> columns = new LinkedHashMap<>();
        for (Field field : collectFields(entity)) {
            if (Modifier.isStatic(field.getModifiers()) || field.getAnnotation(Transient.class) != null) {
                continue;
            }
            Id id = field.getAnnotation(Id.class);
            Column column = field.getAnnotation(Column.class);
            if (id == null && column == null) {
                continue;
            }
            String name = columnName(field);
            boolean nullable = id == null && (column == null || column.nullable());
            boolean lob = field.getAnnotation(Lob.class) != null;
            // JPA's default @Column.length of 255 applies only to strings. Do not compare lengths for dates, numbers, or booleans.
            int length = field.getType() == String.class && !lob
                    ? (column != null ? column.length() : 255)
                    : 0;
            columns.put(name, new ExpectedColumn(name, nullable, length));
        }
        return columns;
    }

    private static String columnName(Field field) {
        Column column = field.getAnnotation(Column.class);
        if (column != null && !column.name().isEmpty()) {
            return column.name();
        }
        return camelToUnderscores(field.getName());
    }

    /** Match Spring Boot's default CamelCaseToUnderscoresNamingStrategy. */
    private static String camelToUnderscores(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    private static List<Field> collectFields(Class<?> entity) {
        List<Field> fields = new ArrayList<>();
        Class<?> current = entity;
        while (current != null && current != Object.class) {
            fields.addAll(Arrays.asList(current.getDeclaredFields()));
            current = current.getSuperclass();
        }
        return fields;
    }

    private static Map<String, ColumnMeta> readColumns(DatabaseMetaData meta, String table) throws SQLException {
        Map<String, ColumnMeta> result = new LinkedHashMap<>();
        for (String pattern : tableNamePatterns(table)) {
            try (ResultSet rs = meta.getColumns(null, null, pattern, null)) {
                while (rs.next()) {
                    String column = rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT);
                    boolean nullable = "YES".equalsIgnoreCase(rs.getString("IS_NULLABLE"));
                    int size = rs.getInt("COLUMN_SIZE");
                    result.put(column, new ColumnMeta(column, nullable, size));
                }
            }
            if (!result.isEmpty()) {
                return result;
            }
        }
        return result;
    }

    private static Map<String, IndexMeta> readIndexes(DatabaseMetaData meta, String table) throws SQLException {
        Map<String, IndexMeta> result = new LinkedHashMap<>();
        // Merge the unique and non-unique metadata queries because some drivers return only non-unique indexes for false.
        for (boolean unique : new boolean[]{true, false}) {
            for (String pattern : tableNamePatterns(table)) {
                boolean found = false;
                try (ResultSet rs = meta.getIndexInfo(null, null, pattern, unique, false)) {
                    while (rs.next()) {
                        String indexName = rs.getString("INDEX_NAME");
                        if (indexName == null) {
                            continue;
                        }
                        boolean nonUnique = rs.getBoolean("NON_UNIQUE");
                        short ordinal = rs.getShort("ORDINAL_POSITION");
                        String column = rs.getString("COLUMN_NAME");
                        IndexMeta index = result.computeIfAbsent(
                                indexName.toUpperCase(Locale.ROOT), key -> new IndexMeta());
                        index.unique = !nonUnique;
                        while (index.columns.size() < ordinal) {
                            index.columns.add(null);
                        }
                        index.columns.set(ordinal - 1, column);
                        found = true;
                    }
                }
                if (found) {
                    break;
                }
            }
        }
        return result;
    }

    private static List<String> readPrimaryKeys(DatabaseMetaData meta, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        for (String pattern : tableNamePatterns(table)) {
            try (ResultSet rs = meta.getPrimaryKeys(null, null, pattern)) {
                while (rs.next()) {
                    String column = rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT);
                    short seq = rs.getShort("KEY_SEQ");
                    while (columns.size() < seq) {
                        columns.add(null);
                    }
                    columns.set(seq - 1, column);
                }
            }
            if (!columns.isEmpty()) {
                return columns;
            }
        }
        return columns;
    }

    /**
     * Try both table-name cases. H2 stores unquoted names in uppercase and matches
     * metadata case-sensitively; MySQL's information_schema LIKE match is case-insensitive.
     */
    private static List<String> tableNamePatterns(String table) {
        return List.of(table, table.toUpperCase(Locale.ROOT));
    }

    private record ExpectedColumn(String name, boolean nullable, int length) {
    }

    private static final class ColumnMeta {
        private final String name;
        private final boolean nullable;
        private final int size;

        private ColumnMeta(String name, boolean nullable, int size) {
            this.name = name;
            this.nullable = nullable;
            this.size = size;
        }
    }

    private static final class IndexMeta {
        private boolean unique;
        /** Column names in ORDINAL_POSITION order. A null placeholder means the driver did not supply that position. */
        private final List<String> columns = new ArrayList<>();
    }
}
