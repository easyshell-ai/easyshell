package db.support;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MySqlCheckMetadataTest {
    @Test void decodesObservedMysql80CharsetEnumDelimitersOnly() throws Exception {
        assertEquals("(`phase` = _utf8mb4'SINGLE_MODEL') and (`stage` = _utf8mb4'NONE')",
                MySqlCheckMetadata.executable("(`phase` = _utf8mb4\\'SINGLE_MODEL\\') and (`stage` = _utf8mb4\\'NONE\\')"));
    }
    @Test void preservesOrdinaryLiteralsEscapesWhitespaceAndQuotedIdentifiers() throws Exception {
        String sql = "`a\\b` = 'a\\'b  c' AND x = _utf8mb4'NORMAL' AND y = 'doubled''quote'";
        assertEquals(sql, MySqlCheckMetadata.executable(sql));
        assertEquals("x >= 0 AND x = y + z", MySqlCheckMetadata.executable("x >= 0 AND x = y + z"));
    }
    @Test void rejectsUnknownEscapedPayloadRatherThanStrippingItsBackslashes() {
        for (String sql : new String[]{"x = _utf8mb4\\'a\\\\b\\'", "x = _utf8mb4\\'a\\'b\\'", "x = \\'A\\'", "x = 'unterminated"}) {
            assertThrows(java.sql.SQLException.class, () -> MySqlCheckMetadata.executable(sql), sql);
        }
    }
}
