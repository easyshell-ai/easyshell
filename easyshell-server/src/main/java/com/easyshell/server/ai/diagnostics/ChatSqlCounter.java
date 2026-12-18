package com.easyshell.server.ai.diagnostics;

import com.mysql.cj.MysqlConnection;
import com.mysql.cj.Query;
import com.mysql.cj.interceptors.QueryInterceptor;
import com.mysql.cj.log.Log;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ServerSession;

import java.util.Properties;
import java.util.function.Supplier;

/** Opt in via Connector/J queryInterceptors. Count top-level calls including transaction control. */
public final class ChatSqlCounter implements QueryInterceptor {
    @Override public ChatSqlCounter init(MysqlConnection connection, Properties properties, Log logger) { return this; }
    @Override public boolean executeTopLevelOnly() { return true; }
    @Override public void destroy() {}

    @Override
    public <T extends Resultset> T preProcess(Supplier<String> sql, Query query) {
        ChatReadTrace.statement();
        return null;
    }

    @Override
    public <T extends Resultset> T postProcess(Supplier<String> sql, Query query, T result, ServerSession server) {
        return null;
    }
}
