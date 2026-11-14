package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.TeamTranscriptAppender;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;

class TeamConsultationBoundaryTest {
    @ParameterizedTest
    @ValueSource(strings={"claim","renew","admit","summary","cancel","advance"})
    void rejectsAmbientBeforeAnyTransactionOrPersistenceOperation(String operation) {
        var em=mock(EntityManager.class); var manager=mock(PlatformTransactionManager.class);
        var service=new DefaultTeamConsultationService(em,mock(AiChatSessionRepository.class),mock(AiTeamWorkItemRepository.class),
                mock(AiTeamRunRepository.class),mock(AiTeamCallRepository.class),mock(AiTeamModelInputRepository.class),
                mock(TeamConsultationPorts.Policy.class),mock(TeamConsultationPorts.Inputs.class),mock(TeamConsultationPorts.Transcript.class),
                mock(TeamTranscriptAppender.class),mock(TeamExecutionDependencies.LifecycleEvents.class),mock(LiteUserAccess.class),
                new ObjectMapper(),Clock.systemUTC(),manager);
        var root=new WorkRef("s","t","w"); var run=new RunRef(root,"r");
        var lease=new Lease(run,"worker",1,0,Instant.parse("2090-01-01T00:00:00Z"));
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(RuntimeException.class,()->{
                switch(operation) {
                    case "claim" -> service.claim(new Claim(root,0,"worker",Duration.ofSeconds(30)));
                    case "renew" -> service.renew(new Renew(lease,Duration.ofSeconds(30)));
                    case "admit" -> service.admitCall(new AdmitCall(lease,"config","input","digest",100,20));
                    case "summary" -> service.commitSummaryResult(new CommitResult(new CallRef(run,"c"),lease,0,new AnswerUnknownUsage("answer")));
                    case "cancel" -> service.cancelTree(new CancelTree(root,0,0,new UserCancellation(new Initiator("2","127.0.0.1"))));
                    case "advance" -> service.advanceRoot(new AdvanceRoot(root,0,0,"digest"));
                    default -> throw new AssertionError(operation);
                }
            });
            verifyNoInteractions(em,manager);
        } finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
}
