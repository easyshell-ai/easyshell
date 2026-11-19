package com.easyshell.server.service;

import com.easyshell.server.repository.JobRepository;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class JobLogBufferTest {
    @Test
    void flushJoinsBufferedLinesIntoOneAtomicAppend() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, true, 262144);
        buffer.append("job", "one");
        buffer.append("job", "two");
        buffer.flush("job");
        verify(jobs).appendOutputAtomically(eq("job"), eq("one\ntwo"), eq("\n"), eq(262144));
        buffer.flush("job");
        verifyNoMoreInteractions(jobs);
    }

    @Test
    void disabledBufferDoesNotWrite() {
        var jobs = mock(JobRepository.class);
        var buffer = new JobLogBuffer(jobs, false, 262144);
        buffer.append("job", "one");
        buffer.flushAll();
        verifyNoInteractions(jobs);
    }
}
