package db.finalmigration;

import db.support.ChatContinuationFingerprintSchema;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Split continuation fingerprint into authorization and runtime digests. */
public class V1_2_29__chat_continuation_fingerprint_split extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return ChatContinuationFingerprintSchema.checksum();
    }

    @Override
    public void migrate(Context context) throws Exception {
        ChatContinuationFingerprintSchema.install(context.getConnection());
    }
}
