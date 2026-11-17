package com.easyshell.server.service;

import com.easyshell.server.ai.resource.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.ai.team.execution.contract.BoundScopeSnapshot;
import com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.*;
import com.easyshell.server.repository.AgentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Native source rows + shared production scope codec. This isolates source admission; the
 * separate ResourceDispatchIntegrationTest exercises normal confirm -> real unique gate. */
class TeamDispatchProvenanceTest {
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    DispatchProvenanceService service;
    ResourceScope scope;
    String childJson;
    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:team_dispatch_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(source); tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY,resource_agent_id varchar,archived_at timestamp)");
        jdbc.execute("CREATE TABLE ai_team_topic(id varchar PRIMARY KEY,session_id varchar,state varchar)");
        jdbc.execute("CREATE TABLE ai_team_work_item(id varchar PRIMARY KEY,session_id varchar,topic_id varchar,root_work_item_id varchar,parent_work_item_id varchar,depth int,initiator_user_id bigint,binding_resource_agent_id varchar,scope_snapshot_id varchar,scope_schema_version int,scope_digest varchar,scope_captured_at timestamp,scope_snapshot_json clob,scope_membership_revision bigint,parent_scope_snapshot_id varchar,cancellation_generation bigint,root_cancellation_generation bigint,state varchar,outcome varchar,deadline_at timestamp,lease_expires_at timestamp,active_run_id varchar,fence_token bigint)");
        jdbc.execute("CREATE TABLE ai_team_call(id varchar PRIMARY KEY,session_id varchar,topic_id varchar,work_item_id varchar,run_id varchar,call_kind varchar,status varchar,admission_fence bigint,scope_snapshot_id varchar)");
        jdbc.execute("CREATE TABLE cluster(id bigint PRIMARY KEY,membership_revision bigint)");
        jdbc.execute("CREATE TABLE cluster_agent(cluster_id bigint,agent_id varchar)");
        jdbc.execute("CREATE TABLE host_identity(agent_id varchar PRIMARY KEY,generation bigint,active boolean)");
        jdbc.execute("CREATE TABLE agent(id varchar PRIMARY KEY)");
        jdbc.execute("CREATE TABLE resource_ai_agent(id varchar PRIMARY KEY,resource_type varchar,resource_id varchar,resource_generation bigint,archived boolean)");
        jdbc.update("INSERT INTO ai_chat_session VALUES('s','binding',NULL)"); jdbc.update("INSERT INTO ai_team_topic VALUES('t','s','OPEN')");
        jdbc.update("INSERT INTO cluster VALUES(7,9)"); jdbc.update("INSERT INTO cluster_agent VALUES(7,'host')");
        jdbc.update("INSERT INTO agent VALUES('host')"); jdbc.update("INSERT INTO host_identity VALUES('host',3,true)");
        jdbc.update("INSERT INTO resource_ai_agent VALUES('binding','CLUSTER','7',0,false)");
        scope=new ResourceScope("binding",ResourceType.CLUSTER,"7",0,42L,"192.0.2.1",List.of(new ResourceScope.HostTarget("host",3)),9);
        var root=BoundScopeSnapshot.root(new WorkRef("s","t","root"),scope,"capture",Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        var child=root.inherit(new WorkRef("s","t","child"));
        var codec=new RuntimeBoundModelScopeCodec(new ObjectMapper());
        var capture=new BoundReadCaptureRef(1,"capture",BoundScopeSnapshot.PROFILE,root.capabilityDigest(),"a".repeat(64));
        childJson=codec.encodeBound(child,capture);
        insert("root",null,root.snapshotId(),null,root.capabilityDigest(),root.capturedAt(),codec.encodeBound(root,capture),"WAITING_CHILDREN",null);
        insert("child","root",child.snapshotId(),root.snapshotId(),root.capabilityDigest(),root.capturedAt(),childJson,"RUNNING",LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
        jdbc.update("INSERT INTO ai_team_call VALUES('model','s','t','child','run','MODEL','RUNNING',4,?)",child.snapshotId());
        var memberships=new ClusterMembershipService(jdbc);
        service=new DispatchProvenanceService(jdbc,memberships,new HostIdentityService(jdbc,mock(AgentRepository.class)),new ObjectMapper());
    }
    private void insert(String id,String parent,String snapshot,String parentSnapshot,String digest,Instant at,String document,String state,LocalDateTime lease) {
        jdbc.update("INSERT INTO ai_team_work_item VALUES(?,'s','t','root',?,?,42,'binding',?,2,?,?,?,?,?,0,? ,?,NULL,?,?,?,4)",
                id,parent,parent==null?0:1,snapshot,digest,LocalDateTime.ofInstant(at,ZoneOffset.UTC),document,9,parentSnapshot,
                parent==null?null:0L,state,LocalDateTime.now(ZoneOffset.UTC).plusMinutes(15),lease,parent==null?null:"run");
    }
    DispatchSource source() { return DispatchSource.teamWork("child","model","192.0.2.1"); }
    @Test void retiredTeamSourceCannotAuthorizeDispatchEvenWithPreviouslyValidLiveRows() {
        assertThatThrownBy(() -> tx.execute(s -> service.capture(source(), 42L, scope)))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_team_work_item", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM ai_team_call WHERE id='model'", String.class)).isEqualTo("RUNNING");
    }
    @Test void mismatchedActorIpParentCallFenceAndScopeNeverProduceProvenance() {
        assertThatThrownBy(()->tx.execute(s->service.capture(source(),99L,scope))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->tx.execute(s->service.capture(DispatchSource.teamWork("child","model","192.0.2.2"),42L,scope))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->tx.execute(s->service.capture(DispatchSource.teamWork("child","missing","192.0.2.1"),42L,scope))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(()->tx.execute(s->service.capture(source(),42L,null))).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_team_call SET admission_fence=3");
        assertThatThrownBy(()->tx.execute(s->service.capture(source(),42L,scope))).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_team_call SET admission_fence=4");
        jdbc.update("UPDATE ai_team_work_item SET scope_snapshot_json=? WHERE id='child'",childJson.replace("\"workItemId\":\"child\"","\"workItemId\":\"outside\""));
        assertThatThrownBy(()->tx.execute(s->service.capture(source(),42L,scope))).isInstanceOf(BusinessException.class);
    }
}
