package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.entity.AiTeamCall;
import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConsultationReservationsTest {
    @Test void envelopesRemainSpendableWhenRootFreeBalanceIsZero() {
        var root = new AiTeamWorkItem(); root.setMaxTokens(3000L); root.setConsumedTokens(0L); root.setReservedTokens(3000L);
        assertEquals(0L, root.getMaxTokens() - root.getConsumedTokens() - root.getReservedTokens());
        var child = new AiTeamWorkItem(); child.setParentReservedTokens(1000L);
        var planning = new AiTeamCall(); planning.setResultRefJson("{\"summaryReservedTokens\":1000}");
        assertEquals(1000L, ConsultationReservations.expert(child));
        assertEquals(1000L, ConsultationReservations.summary(planning, new ObjectMapper()));
        child.setParentReservedTokens(null);
        assertThrows(RuntimeException.class, () -> ConsultationReservations.expert(child));
    }
}
