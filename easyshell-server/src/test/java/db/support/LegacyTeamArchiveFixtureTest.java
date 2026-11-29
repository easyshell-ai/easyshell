package db.support;

import org.junit.jupiter.api.Test;
import java.sql.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** Offline archive adapter contract. Deliberately not registered in Spring or production Flyway. */
class LegacyTeamArchiveFixtureTest {
    record HistoricalCall(String sourceId,String sessionId,String evidence) {}
    static HistoricalCall read(Connection c,String id)throws SQLException {
        try(var p=c.prepareStatement("SELECT source_id,session_id,payload_json,payload_sha256 FROM legacy_team_archive WHERE source_table='ai_team_call' AND source_id=?")) {
            p.setString(1,id);
            try(var r=p.executeQuery()){
                if(!r.next())throw new SQLException("ARCHIVE_NOT_FOUND");
                try {
                    String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(r.getString(3).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    if(!digest.equals(r.getString(4)))throw new SQLException("ARCHIVE_DIGEST_MISMATCH");
                } catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
                return new HistoricalCall(r.getString(1),r.getString(2),r.getString(3));
            }
        }
    }
    @Test void unknownEvidenceRemainsReadOnlyAndDoesNotCreateExecutableCalls()throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:archive_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE","sa","")) {
            FinalSchemaInstaller.installReleasedBaseline(c);
            FinalSchemaInstaller.installFinal(c);
            FinalSchemaInstaller.executeResource(c,"/final-schema/legacy-team-archive.sql");
            var history=read(c,"unknown-call");
            assertEquals("old-group",history.sessionId());
            assertTrue(history.evidence().contains("UNKNOWN"));
            try(var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM ai_resource_tool_call")){r.next();assertEquals(0,r.getInt(1));}
            try(var s=c.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM ai_chat_run_snapshot")){r.next();assertEquals(0,r.getInt(1));}
            try(var s=c.createStatement()){s.execute("UPDATE legacy_team_archive SET payload_json='{}'");}
            assertThrows(SQLException.class,()->read(c,"unknown-call"));
        }
    }
}
