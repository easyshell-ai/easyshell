package com.easyshell.server.ai.service;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.JobRepository;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiSchedulerCompletionTest {
    @Test void bookkeepingFailureCannotTurnCommittedExecutionOrConfirmationIntoFailed() {
        var report=new com.easyshell.server.ai.model.entity.AiInspectReport();report.setExecutionTaskId("real");report.setStatus("running");
        AiSchedulerService.preserveCommittedExecution(report);assertEquals("running",report.getStatus());
        report.setExecutionTaskId(null);report.setPendingTaskId("pending");report.setStatus("pending_confirmation");
        AiSchedulerService.preserveCommittedExecution(report);assertEquals("pending_confirmation",report.getStatus());
    }
    @Test void onlyExplicitlyCompletedSuccessfulJobsProduceSuccess() throws Exception {
        var ctor=AiSchedulerService.class.getConstructors()[0];
        Object[] args=new Object[ctor.getParameterCount()];JobRepository jobs=null;
        for(int i=0;i<args.length;i++) {
            args[i]=mock(ctor.getParameterTypes()[i]);
            if(args[i] instanceof JobRepository repository) jobs=repository;
        }
        var service=(AiSchedulerService)ctor.newInstance(args);
        var tasks=mock(com.easyshell.server.repository.TaskRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"executionTasks",tasks);
        var task=new com.easyshell.server.model.entity.Task();task.setTotalCount(1);
        when(tasks.findById("t")).thenReturn(java.util.Optional.of(task));
        var method=AiSchedulerService.class.getDeclaredMethod("determineTaskStatus",String.class);method.setAccessible(true);
        var job=new Job();when(jobs.findByTaskId("t")).thenReturn(List.of(job));
        for(Integer state:new Integer[]{null,0,1}) {
            job.setStatus(state);job.setExitCode(0);assertEquals("running",method.invoke(service,"t"));
        }
        for(int state:new int[]{3,4}) {job.setStatus(state);assertEquals("failed",method.invoke(service,"t"));}
        job.setStatus(2);job.setExitCode(null);assertEquals("failed",method.invoke(service,"t"));
        job.setExitCode(1);assertEquals("failed",method.invoke(service,"t"));
        job.setExitCode(0);assertEquals("success",method.invoke(service,"t"));
        task.setTotalCount(2);assertEquals("running",method.invoke(service,"t"));
        when(jobs.findByTaskId("t")).thenReturn(List.of());assertEquals("running",method.invoke(service,"t"));
    }
}
