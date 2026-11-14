package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.team.execution.contract.VerifiedScopeDocument;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

class VerifiedScopeDocumentTest {
    @Test void factoryRequiresCodecAndMatchingTrustedMetadata() {
        var at=Instant.parse("2026-11-14T00:00:00Z"); var actor=new Initiator("1","127.0.0.1");
        var expected=new ModelScopeCodec.Expected("snapshot",1,"digest",at,"s",actor,null);
        var scope=new NoResourceScope("snapshot",1,"digest",at,"s",actor);
        assertEquals(scope,VerifiedScopeDocument.verify("{}",expected,(json,e)->scope).scope());
        assertThrows(IllegalArgumentException.class,()->VerifiedScopeDocument.verify("{}",expected,
                (json,e)->new NoResourceScope("different",1,"digest",at,"s",actor)));
        assertThrows(NullPointerException.class,()->VerifiedScopeDocument.verify("{}",expected,null));
    }
}
