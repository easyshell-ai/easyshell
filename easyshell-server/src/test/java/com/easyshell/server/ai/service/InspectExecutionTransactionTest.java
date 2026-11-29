package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class InspectExecutionTransactionTest {
    @Test void reportFailureRollsBackTaskEvidenceAndPreventsAfterCommitSend() {
        var jdbc=database();var tasks=mock(TaskService.class);var reports=mock(AiInspectReportRepository.class);
        var service=service(jdbc,tasks,reports);var sent=new AtomicInteger();
        when(tasks.createAndDispatch(any(),eq(2L))).thenAnswer(call->{
            jdbc.update("INSERT INTO proof VALUES ('attempt')");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
                @Override public void afterCommit(){sent.incrementAndGet();}
            });return task("executed");
        });
        when(reports.saveAndFlush(any())).thenThrow(new IllegalStateException("report unavailable"));
        assertThrows(IllegalStateException.class,()->service.create(schedule(),new TaskCreateRequest()));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM proof",Integer.class));assertEquals(0,sent.get());
    }

    @Test void rejectedAttemptEndsBeforeDurableConfirmationAndBindingCommit() {
        var jdbc=database();var tasks=mock(TaskService.class);var reports=mock(AiInspectReportRepository.class);
        var service=service(jdbc,tasks,reports);
        when(tasks.createAndDispatch(any(),eq(2L))).thenAnswer(call->{jdbc.update("INSERT INTO proof VALUES ('rolled-back')");throw new BusinessException(449,"confirm");});
        when(tasks.submitForConfirmation(any(),eq(2L),eq("scheduled"),isNull())).thenAnswer(call->{
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM proof",Integer.class));
            jdbc.update("INSERT INTO proof VALUES ('pending')");return task("pending-task");
        });
        when(reports.saveAndFlush(any())).thenAnswer(call->{var report=call.getArgument(0,com.easyshell.server.ai.model.entity.AiInspectReport.class);report.setId(7L);return report;});
        var result=service.create(schedule(),new TaskCreateRequest());
        assertEquals("pending_confirmation",result.report().getStatus());assertEquals("pending-task",result.report().getPendingTaskId());
        assertEquals("pending",jdbc.queryForObject("SELECT id FROM proof",String.class));
        assertEquals("pending-task",jdbc.queryForObject("SELECT task_id FROM ai_inspect_report_task_binding",String.class));
    }

    private JdbcTemplate database(){
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE proof(id VARCHAR(64))");jdbc.execute("CREATE TABLE ai_inspect_report_task_binding(report_id BIGINT,task_id VARCHAR(64))");return jdbc;
    }
    private InspectExecutionService service(JdbcTemplate jdbc,TaskService tasks,AiInspectReportRepository reports){
        var service=new InspectExecutionService(tasks,reports,jdbc);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"transactionManager",new DataSourceTransactionManager(jdbc.getDataSource()));return service;
    }
    private AiScheduledTask schedule(){var value=new AiScheduledTask();value.setId(1L);value.setCreatedBy(99L);value.setExecutionUserId(2L);return value;}
    private Task task(String id){var task=new Task();task.setId(id);return task;}
}
