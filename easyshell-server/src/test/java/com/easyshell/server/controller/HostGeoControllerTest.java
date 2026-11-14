package com.easyshell.server.controller;

import com.easyshell.server.model.vo.HostGeoVO;
import com.easyshell.server.service.geo.HostGeoService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class HostGeoControllerTest {
    @Test
    void readDelegatesIdentityAndHostWithNoStoreAndFixedDisplayContract() throws Exception {
        var service = mock(HostGeoService.class);
        var auth = UsernamePasswordAuthenticationToken.authenticated(7L, null, List.of());
        var expected = new HostGeoVO("host", "agent_report", "private", null, null, null,
                "unknown", null, null, "NON_PUBLIC_ADDRESS");
        when(service.read("host", auth)).thenReturn(expected);
        var response = new MockHttpServletResponse();
        var actual = new HostGeoController(service).read("host", auth, response).getData();
        assertSame(expected, actual);
        assertEquals("no-store", response.getHeader("Cache-Control"));
        var json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL).valueToTree(actual);
        Set<String> fields = new HashSet<>();
        json.fieldNames().forEachRemaining(fields::add);
        assertEquals(Set.of("agentId", "addressSource", "addressScope", "countryCode", "region", "city",
                "source", "databaseVersion", "lookedUpAt", "unknownReason"), fields);
        assertTrue(json.get("countryCode").isNull());
        assertTrue(json.get("lookedUpAt").isNull());
        verify(service).read("host", auth);
        verifyNoMoreInteractions(service);
    }

    @Test
    void endpointAcceptsOnlyStoredHostIdentityAndHasOneReadOperation() {
        var methods = HostGeoController.class.getDeclaredMethods();
        assertEquals(1, methods.length);
        assertArrayEquals(new String[]{"/{agentId}/geo"}, methods[0].getAnnotation(GetMapping.class).value());
        assertEquals(3, methods[0].getParameterCount());
        assertEquals("hasRole('USER')", HostGeoController.class.getAnnotation(PreAuthorize.class).value());
    }

    @Test
    void httpReadUsesStoredHostEvenWhenCallerSuppliesAnIpParameter() throws Exception {
        var service = mock(HostGeoService.class);
        var auth = UsernamePasswordAuthenticationToken.authenticated(7L, null, List.of());
        when(service.read("host", auth)).thenReturn(new HostGeoVO("host", "legacy", "private",
                null, null, null, "unknown", null, null, "NON_PUBLIC_ADDRESS"));
        MockMvcBuilders.standaloneSetup(new HostGeoController(service)).build()
                .perform(get("/api/v1/host/host/geo").principal(auth).param("ip", "8.8.8.8"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.agentId").value("host"))
                .andExpect(jsonPath("$.data.addressScope").value("private"))
                .andExpect(jsonPath("$.data.source").value("unknown"));
        verify(service).read("host", auth);
        verifyNoMoreInteractions(service);
    }
}
