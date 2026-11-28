package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.FileTransferRequest;
import com.easyshell.server.model.vo.FileInfoVO;
import com.easyshell.server.model.vo.FileTransferResultVO;
import com.easyshell.server.service.FileProxyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FileTransferServiceTest {

    @TempDir
    Path tempDir;

    private final FileProxyService files = mock(FileProxyService.class);
    private FileTransferServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new FileTransferServiceImpl(files, tempDir.toString(), 1);
    }

    private FileTransferRequest request(String source, String target, String sourcePath,
                                        String targetPath, String policy, boolean createDir) {
        FileTransferRequest request = new FileTransferRequest();
        request.setSourceAgentId(source);
        request.setTargetAgentId(target);
        request.setSourcePath(sourcePath);
        request.setTargetPath(targetPath);
        request.setConflictPolicy(policy);
        request.setCreateTargetDir(createDir);
        return request;
    }

    private void sourceReturns(byte[] content) {
        when(files.downloadFile(eq("source"), anyString())).thenReturn(ResponseEntity.ok((StreamingResponseBody) out -> out.write(content)));
    }

    @Test
    void transfersOneFileThroughTemporaryStorageAndCleansUp() throws Exception {
        sourceReturns("hello".getBytes(StandardCharsets.UTF_8));
        when(files.listFiles("target", "/backup")).thenReturn(List.of());

        FileTransferResultVO result = service.transfer(request(
                "source", "target", "/data/a.log", "/backup", "rename", false));

        assertEquals("/backup/a.log", result.getTargetPath());
        assertFalse(result.isSkipped());
        verify(files).uploadFile(eq("target"), eq("/backup"), eq("a.log"), eq(5L), any(InputStream.class));
        try (var stream = Files.list(tempDir)) {
            assertEquals(0, stream.count(), "relay temp file must be deleted");
        }
    }

    @Test
    void renamesWhenTargetNameExists() throws Exception {
        sourceReturns(new byte[]{1});
        when(files.listFiles("target", "/backup")).thenReturn(List.of(
                FileInfoVO.builder().name("a.log").dir(false).build(),
                FileInfoVO.builder().name("a (1).log").dir(false).build()));

        FileTransferResultVO result = service.transfer(request(
                "source", "target", "/data/a.log", "/backup", "rename", false));

        assertEquals("/backup/a (2).log", result.getTargetPath());
        verify(files).uploadFile(eq("target"), eq("/backup"), eq("a (2).log"), eq(1L), any(InputStream.class));
    }

    @Test
    void skipsWhenTargetNameExists() {
        FileTransferRequest request = request("source", "target", "/data/a.log", "/backup", "skip", false);
        when(files.listFiles("target", "/backup")).thenReturn(List.of(
                FileInfoVO.builder().name("a.log").dir(false).build()));

        FileTransferResultVO result = service.transfer(request);

        assertTrue(result.isSkipped());
        assertNull(result.getTargetPath());
        verify(files, never()).downloadFile(anyString(), anyString());
        verify(files, never()).uploadFile(anyString(), anyString(), anyString(), anyLong(), any());
    }

    @Test
    void createsTargetDirectoryWhenRequested() {
        FileTransferRequest request = request("source", "target", "/data/a.log", "/backup", "rename", true);
        when(files.listFiles("target", "/backup")).thenReturn(List.of());
        sourceReturns(new byte[]{1});

        service.transfer(request);

        verify(files).mkdir("target", "/backup");
    }

    @Test
    void rejectsSameHostTransfer() {
        FileTransferRequest request = request("host", "host", "/data/a.log", "/backup", "rename", false);

        BusinessException error = assertThrows(BusinessException.class, () -> service.transfer(request));
        assertEquals(400, error.getCode());
        assertEquals("FILE_TRANSFER_INVALID", error.getErrorCode());
    }

    @Test
    void cleansTemporaryFileWhenTargetUploadFails() throws Exception {
        sourceReturns("hello".getBytes(StandardCharsets.UTF_8));
        when(files.listFiles("target", "/backup")).thenReturn(List.of());
        doThrow(new BusinessException(500, "FILE_TRANSFER_FAILED", "upload failed"))
                .when(files).uploadFile(eq("target"), eq("/backup"), eq("a.log"), eq(5L), any(InputStream.class));

        assertThrows(BusinessException.class, () -> service.transfer(request(
                "source", "target", "/data/a.log", "/backup", "rename", false)));

        try (var stream = Files.list(tempDir)) {
            assertEquals(0, stream.count(), "failed relay must not leave a temp file");
        }
    }
}
