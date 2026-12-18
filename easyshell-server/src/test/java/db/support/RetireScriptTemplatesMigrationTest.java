package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RetireScriptTemplatesMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.82, 1.2.83", "migration, 1.2.111, 1.2.112"})
    void retiresOnlyUnreferencedOriginals(String location, String previous, String latest) throws Exception {
        String url = "jdbc:h2:mem:starters_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var flyway = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location);
            flyway.target(previous).load().migrate();
            try (var insert = connection.prepareStatement("""
                    INSERT INTO script(id,name,description,content,script_type,is_public,is_template,version)
                    VALUES(?, '系统信息检查', '检查操作系统版本、内核版本、运行时间、内存和磁盘使用情况', ?, 'bash', true, true, 1)
                    """)) {
                for (int id = 1; id <= 13; id++) {
                    insert.setInt(1, id);
                    insert.setString(2, "#!/bin/bash\nuname -a\necho '---'\ncat /etc/os-release 2>/dev/null || echo 'N/A'"
                            + "\necho '---'\nuptime\necho '---'\nfree -h\necho '---'\ndf -h");
                    insert.executeUpdate();
                }
            }
            sql.executeUpdate("UPDATE script SET is_template=false WHERE id=1");
            sql.executeUpdate("UPDATE script SET content='echo custom' WHERE id=2");
            sql.executeUpdate("UPDATE script SET version=2 WHERE id=3");
            sql.executeUpdate("UPDATE script SET created_by=1 WHERE id=4");
            sql.executeUpdate("UPDATE script SET supported_os='ubuntu' WHERE id=5");
            sql.executeUpdate("UPDATE script SET description='edited' WHERE id=6");
            sql.executeUpdate("UPDATE script SET is_public=false WHERE id=7");
            sql.executeUpdate("INSERT INTO task(id,name,status,timeout_seconds,script_id) VALUES('old','old',2,60,8)");
            sql.executeUpdate("""
                    INSERT INTO ai_ops_repair_asset(digest,execution_digest,script_id,execution_json)
                    VALUES ('saved','old',9,'{"scriptId":null}'), ('snapshot','other',null,'{"scriptId":10}')
                    """);
            sql.executeUpdate("""
                    INSERT INTO workflow_version(workflow_id,version,definition_json,definition_sha256)
                    VALUES (1,1,'{"nodes":[{"config":{"scriptSource":{"kind":"library-v1","scriptId":"11"}}}]}','old')
                    """);
            sql.executeUpdate("""
                    INSERT INTO ai_ops_repair_attempt(incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                        generation,scope_revision,state,intent_json,before_json)
                    VALUES (1,'i',1,'s',1,'a',1,'r','FAILED','{"execution":{"scriptId":12}}','{}')
                    """);
            var upgraded = flyway.target(latest).load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            assertThat(upgraded.migrate().migrationsExecuted).isZero();
            var remaining = new ArrayList<Integer>();
            try (var rows = sql.executeQuery("SELECT id FROM script ORDER BY id")) {
                while (rows.next()) remaining.add(rows.getInt(1));
            }
            assertThat(remaining).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12);
        }
    }
}
