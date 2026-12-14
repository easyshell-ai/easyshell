package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.vo.HostPermissionQueryVO;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostPermissionQueryTest {
    private HostPermissionQueryService service;
    private JdbcTemplate jdbc;
    private LiteUserAccess users;

    @BeforeEach void setup() {
        jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:lite_targets_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE host_identity(agent_id VARCHAR(64),generation BIGINT,active INT)");
        jdbc.execute("CREATE TABLE agent(id VARCHAR(64))");
        jdbc.update("INSERT INTO agent VALUES ('a'),('b'),('retired')");
        jdbc.update("INSERT INTO host_identity VALUES ('a',2,1),('b',3,1),('retired',1,0),('missing',1,1)");
        users=mock(LiteUserAccess.class);
        service=new HostPermissionQueryService(users,jdbc);
    }

    @Test void everyActiveAccountHasAllCapabilitiesWithoutAclTables() {
        for(long actor:List.of(1L,2L)) {
            assertEquals(List.of(new HostPermissionQueryVO("a",2,true,true,true),new HostPermissionQueryVO("b",3,true,true,true)),
                    service.query(actor,List.of("a","b","retired","missing")));
            assertEquals(List.of("a","b"),service.executeTargets(actor,null,100).agentIds());
        }
        jdbc.update("UPDATE host_identity SET generation=4 WHERE agent_id='a'");
        assertEquals(4,service.query(1,List.of("a")).get(0).generation());
    }

    @Test void cursorPaginationAndInvalidRequestsRemainBounded() {
        var first=service.executeTargets(1,null,1);assertEquals(List.of("a"),first.agentIds());assertEquals("a",first.nextCursor());
        var last=service.executeTargets(1,first.nextCursor(),1);assertEquals(List.of("b"),last.agentIds());assertNull(last.nextCursor());
        assertEquals(400,assertThrows(BusinessException.class,()->service.executeTargets(1,"",1)).getCode());
        assertEquals(400,assertThrows(BusinessException.class,()->service.executeTargets(1,null,101)).getCode());
    }

    @Test void clusterMembershipRequiresAnExactIdentityEvenOnCaseInsensitiveStorage() {
        jdbc.execute("CREATE TABLE cluster_agent(cluster_id BIGINT,agent_id VARCHAR_IGNORECASE(64))");
        jdbc.update("INSERT INTO agent VALUES ('host-α'),('host-A')");
        jdbc.update("INSERT INTO host_identity VALUES ('host-α',4,1),('host-A',5,1)");
        jdbc.update("INSERT INTO cluster_agent VALUES (1,'host-α'),(2,'host-α'),(2,'host-a'),(2,'missing'),(2,'retired')");
        assertEquals(List.of(new HostPermissionQueryVO("host-α", 4, true, true, true)),
                service.queryClusters(1, List.of(1L, 2L), 51));
        jdbc.execute("DROP TABLE cluster_agent");
        assertEquals(503, assertThrows(BusinessException.class,
                () -> service.queryClusters(1, List.of(1L), 51)).getCode());
    }

    @Test void inactiveAccountAndUnavailableStorageFailClosed() {
        doThrow(new BusinessException(401,"Active account required")).when(users).requireActive(3L);
        assertThrows(BusinessException.class,()->service.query(3,List.of("a")));
        assertThrows(BusinessException.class,()->service.executeTargets(3,null,100));
        jdbc.execute("DROP TABLE host_identity");
        assertEquals(503,assertThrows(BusinessException.class,()->service.query(1,List.of("a"))).getCode());
    }
}
