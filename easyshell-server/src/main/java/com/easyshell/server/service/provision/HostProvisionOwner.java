package com.easyshell.server.service.provision;

import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.sql.Connection;
import java.util.concurrent.ConcurrentHashMap;

/** Dedicated connection lifetime lock: different filesystem paths cannot bypass DB ownership. */
@Component
public class HostProvisionOwner implements AutoCloseable {
    private static final ConcurrentHashMap<String, HostProvisionOwner> H2_OWNERS = new ConcurrentHashMap<>();
    private final DataSource source;
    private Connection connection;
    private String name;
    private boolean mysql;
    public HostProvisionOwner(DataSource source) { this.source = source; }

    public synchronized void acquire() throws Exception {
        connection = source.getConnection();
        String product = connection.getMetaData().getDatabaseProductName();
        mysql = product.equals("MySQL");
        if (mysql) {
            try (var statement = connection.createStatement(); var row = statement.executeQuery("SELECT DATABASE()")) {
                row.next(); name = "easyshell:provision:" + row.getString(1);
            }
            if (name.length() > 64) throw new IllegalStateException("Provision lock name too long");
            try (var statement = connection.prepareStatement("SELECT GET_LOCK(?,0)")) {
                statement.setString(1, name);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || rows.getInt(1) != 1) throw new IllegalStateException("Provision owner already active");
                }
            }
        } else if (product.equals("H2")) {
            name = connection.getMetaData().getURL();
            if (H2_OWNERS.putIfAbsent(name, this) != null) throw new IllegalStateException("Provision owner already active");
        } else throw new IllegalStateException("Unsupported provision ownership database");
    }

    public synchronized boolean valid() {
        try {
            if (connection == null || connection.isClosed() || !connection.isValid(2)) return false;
            if (!mysql) return H2_OWNERS.get(name) == this;
            try (var statement = connection.prepareStatement("SELECT IS_USED_LOCK(?)=CONNECTION_ID()")) {
                statement.setString(1, name);
                try (var rows = statement.executeQuery()) { return rows.next() && rows.getBoolean(1); }
            }
        } catch (Exception unavailable) { return false; }
    }

    @Override public synchronized void close() {
        if (!mysql && name != null) H2_OWNERS.remove(name, this);
        if(connection==null)return;
        try {
            if(mysql && name!=null){
                try(var statement=connection.prepareStatement("SELECT RELEASE_LOCK(?)")){
                    statement.setString(1,name);
                    try(var rows=statement.executeQuery()){
                        if(!rows.next()||rows.getInt(1)!=1)throw new IllegalStateException("Provision lock release uncertain");
                    }
                }
            }
            connection.close();connection=null;
        } catch(Exception uncertain){
            // Abort the physical connection; returning an advisory-lock holder to the pool is unsafe.
            try{connection.abort(Runnable::run);}catch(Exception abortFailure){throw new IllegalStateException("Provision connection retained: abort/release uncertain");}
            connection=null;
        }
    }
}
