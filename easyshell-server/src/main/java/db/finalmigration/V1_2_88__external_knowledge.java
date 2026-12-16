package db.finalmigration;

import db.support.AssistantSchemaMigration;
import db.support.ExternalKnowledgeSchema;

public class V1_2_88__external_knowledge extends AssistantSchemaMigration {
    public V1_2_88__external_knowledge() { super(ExternalKnowledgeSchema.ddl()); }
}
