package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.controller.AiAttachmentController;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AiAttachmentControllerTest {
    private static final String ID = "123e4567-e89b-42d3-a456-426614174000";
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final UserRepository accounts = mock(UserRepository.class);
    private final AiAttachmentController controller = new AiAttachmentController(attachments, new LiteUserAccess(accounts),
            mock(AttachmentLibrary.class));
    private MockMvc mvc;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var user = new User(); user.setId(2L); user.setStatus(1);
        when(accounts.findById(2L)).thenReturn(Optional.of(user));
    }

    private Authentication user() {
        return new UsernamePasswordAuthenticationToken(2L, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    /** Endpoint inventory: every resource path reaches the shared service account/resource guard. */
    @ParameterizedTest
    @ValueSource(strings = {"metadata", "download"})
    void resourceEndpointsPassOpaqueIdAndCurrentAccount(String endpoint) throws Exception {
        if (endpoint.equals("metadata")) {
            when(attachments.read(ID, 2L)).thenReturn(new AttachmentService.View(ID, "hello.txt", "text/plain",
                    5, null, null, "TEXT_EXTRACTED", "hello", false, LocalDateTime.now(), "COMPLETE", null, null));
            mvc.perform(get("/api/v1/ai/chat/attachments/{id}", ID).principal(user()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(ID))
                    .andExpect(jsonPath("$.data.parseStatus").value("TEXT_EXTRACTED"))
                    .andExpect(jsonPath("$.data.extractionCoverage").value("COMPLETE"))
                    .andExpect(jsonPath("$.data.truncated").value(false));
            verify(attachments).read(ID, 2L);
        } else {
            when(attachments.download(ID, 2L)).thenReturn(new AttachmentService.Download("hello.txt", 5,
                    new java.io.ByteArrayInputStream("hello".getBytes())));
            mvc.perform(get("/api/v1/ai/chat/attachments/{id}/download", ID).principal(user()))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("Content-Type", "application/octet-stream"))
                    .andExpect(header().longValue("Content-Length", 5))
                    .andExpect(content().string("hello"));
            verify(attachments).download(ID, 2L);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"metadata", "download", "upload"})
    void anonymousDisabledAndAgentIdentityCannotReachService(String endpoint) {
        var disabled = new User(); disabled.setId(3L); disabled.setStatus(0);
        when(accounts.findById(3L)).thenReturn(Optional.of(disabled));
        List<Authentication> identities = Arrays.asList(null,
                new UsernamePasswordAuthenticationToken("agent-id", null, List.of(new SimpleGrantedAuthority("ROLE_AGENT"))),
                new UsernamePasswordAuthenticationToken(3L, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))),
                new UsernamePasswordAuthenticationToken(2L, null));
        for (Authentication identity : identities) {
            assertThatThrownBy(() -> {
                switch (endpoint) {
                    case "metadata" -> controller.read(ID, identity);
                    case "download" -> controller.download(ID, identity);
                    default -> controller.upload(new MockMultipartFile("file", "hello.txt", "text/plain", new byte[]{1}), null, identity);
                }
            }).isInstanceOf(BusinessException.class);
        }
        verifyNoInteractions(attachments);
    }
}
