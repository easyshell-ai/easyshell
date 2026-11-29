package db.support;

import db.migration.V1_2_16_1__job_send_guards;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Historical class is a test oracle only; final installer never loads it. */
class SendLedgerGuardSupportTest {
    @Test void mysqlSendGuardsPreserveAllHistoricalRules() throws Exception {
        var historical=V1_2_16_1__job_send_guards.class.getDeclaredMethod("mysql",String.class,String.class);
        historical.setAccessible(true);
        for(String table:List.of("job_send_attempt","job","task_target_snapshot","task_target_snapshot_item"))
            for(String event:List.of("INSERT","UPDATE","DELETE"))
                assertEquals(historical.invoke(null,table,event),SendLedgerGuardSupport.mysql(table,event),table+" "+event);
    }
}
