package com.easyshell.server.config.schema;

import db.support.FinalSchemaContract;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;

/** Validates the physical schema selected by the final workspace deployment profile. */
@Component
@Profile("workspace-final")
public final class FinalSchemaConsistencyChecker implements ApplicationRunner {
    private final DataSource dataSource;
    private final Environment environment;
    public FinalSchemaConsistencyChecker(DataSource dataSource,Environment environment) {
        this.dataSource=dataSource;
        this.environment=environment;
    }
    @Override public void run(ApplicationArguments args)throws Exception {
        if(environment.acceptsProfiles(org.springframework.core.env.Profiles.of("legacy-team")))
            throw new IllegalStateException("FINAL_SCHEMA_PROFILE_CONFLICT:legacy-team");
        try(var c=dataSource.getConnection()) {
            var failures=FinalSchemaContract.verifyCurrent(c);
            if(!failures.isEmpty())throw new IllegalStateException("FINAL_SCHEMA_CONTRACT:"+String.join(",",failures));
        }
    }
}
