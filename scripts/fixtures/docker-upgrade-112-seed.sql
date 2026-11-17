-- Synthetic records on the pure released 22-table schema, NOT a released image dump.
-- No external endpoints, enabled schedules or unfinished executable tasks.
INSERT INTO sys_user(id,status,role,username,password,email) VALUES
 (91001,1,'admin','upgrade-proof','!disabled-synthetic-hash','proof@example.invalid');
INSERT INTO agent(id,ip,hostname,status,agent_version,os,arch) VALUES
 ('upgrade-proof-agent','192.0.2.10','upgrade-proof-offline',0,'1.1.2','linux','amd64');
INSERT INTO script(id,is_public,is_template,version,created_by,script_type,name,content)
 VALUES(91001,0,0,1,91001,'shell','upgrade-proof-script','echo synthetic-upgrade-proof');
INSERT INTO task(id,status,timeout_seconds,created_by,name,script_type,script_content,source,
 total_count,success_count,failed_count,target_agent_ids)
 VALUES('upgrade-proof-task',2,30,91001,'upgrade-proof-history','shell','echo synthetic-upgrade-proof',
 'manual',1,1,0,'["upgrade-proof-agent"]');
INSERT INTO job(id,task_id,agent_id,status,exit_code,output)
 VALUES('upgrade-proof-job','upgrade-proof-task','upgrade-proof-agent',2,0,'synthetic-upgrade-proof');
INSERT INTO audit_log(id,user_id,username,action,result,resource_type,resource_id,detail)
 VALUES(91001,91001,'upgrade-proof','UPGRADE_PROOF_SEED','SUCCESS','script','91001','synthetic permanent audit');
INSERT INTO system_config(id,config_group,config_key,config_value)
 VALUES(91001,'proof','upgrade.proof.marker','synthetic-retention-marker');
INSERT INTO ai_chat_session(id,user_id,title,message_count,provider)
 VALUES('upgrade-proof-chat',91001,'synthetic chat history',1,'openai');
INSERT INTO ai_chat_message(id,session_id,role,content)
 VALUES(91001,'upgrade-proof-chat','user','synthetic retained message');
INSERT INTO tag(id,name,color) VALUES(91001,'upgrade-proof-tag','#123456');
INSERT INTO agent_tag(agent_id,tag_id) VALUES('upgrade-proof-agent',91001);
INSERT INTO cluster(id,name,created_by) VALUES(91001,'upgrade-proof-cluster',91001);
INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(91001,'upgrade-proof-agent');
