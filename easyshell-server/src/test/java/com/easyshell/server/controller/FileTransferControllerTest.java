package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.FileTransferRequest;
import com.easyshell.server.model.vo.FileTransferResultVO;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.FileTransferService;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FileTransferControllerTest {

    private final FileTransferService transferService = mock(FileTransferService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final FileTransferController controller = new FileTransferController(transferService, audit, acl);
    private final ActiveUser user = new ActiveUser(7L, "user-7");
    private final MockHttpServletRequest request = new MockHttpServletRequest();

    private FileTransferRequest transferRequest() {
        FileTransferRequest value = new FileTransferRequest();
        value.setSourceAgentId("source");
        value.setTargetAgentId("target");
        value.setSourcePath("/data/a.log");
        value.setTargetPath("/backup");
        value.setConflictPolicy("rename");
        value.setCreateTargetDir(true);
        return value;
    }

    @Test
    void transferChecksBothHostsAndAuditsSuccess() {
        when(acl.activeGeneration(7L, "source")).thenReturn(OptionalLong.of(3));
        when(acl.activeGeneration(7L, "target")).thenReturn(OptionalLong.of(4));
        when(transferService.transfer(any())).thenReturn(FileTransferResultVO.builder()
                .targetPath("/backup/a.log").build());

        var response = controller.transfer(transferRequest(), user, request);

        assertEquals(200, response.getCode());
        assertEquals("/backup/a.log", response.getData().getTargetPath());
        verify(acl).activeGeneration(7L, "source");
        verify(acl).activeGeneration(7L, "target");
        verify(audit).log(eq(7L), eq("user-7"), eq("FILE_TRANSFER"), eq("FILE"),
                eq("source"), contains("a.log"), anyString(), eq("success"));
    }

    @Test
    void sourceAccessFailureDoesNotCallTransferService() {
        when(acl.activeGeneration(7L, "source")).thenReturn(OptionalLong.empty());

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller.transfer(transferRequest(), user, request));

        assertEquals(403, error.getCode());
        verifyNoInteractions(transferService);
    }

    @Test
    void targetAccessFailureDoesNotCallTransferService() {
        when(acl.activeGeneration(7L, "source")).thenReturn(OptionalLong.of(3));
        when(acl.activeGeneration(7L, "target")).thenReturn(OptionalLong.empty());

        BusinessException error = assertThrows(BusinessException.class,
                () -> controller.transfer(transferRequest(), user, request));

        assertEquals(403, error.getCode());
        verifyNoInteractions(transferService);
    }

    @Test
    void failedTransferIsAuditedWithoutLeakingTheCause() {
        when(acl.activeGeneration(7L, "source")).thenReturn(OptionalLong.of(3));
        when(acl.activeGeneration(7L, "target")).thenReturn(OptionalLong.of(4));
        when(transferService.transfer(any())).thenThrow(new BusinessException(502, "FILE_TRANSFER_FAILED", "secret path"));

        assertThrows(BusinessException.class, () -> controller.transfer(transferRequest(), user, request));

        verify(audit).log(eq(7L), eq("user-7"), eq("FILE_TRANSFER"), eq("FILE"),
                eq("source"), contains("a.log"), anyString(), eq("failure"));
    }
}
