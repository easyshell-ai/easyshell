package com.easyshell.server.service.provision;

import org.junit.jupiter.api.Test;
import javax.sql.DataSource;
import java.sql.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class HostProvisionOwnerPoolTest {
    private record Fixture(HostProvisionOwner owner,Connection connection,PreparedStatement release,ResultSet released){}
    private Fixture fixture()throws Exception{
        var source=mock(DataSource.class);var connection=mock(Connection.class);var meta=mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);when(connection.getMetaData()).thenReturn(meta);when(meta.getDatabaseProductName()).thenReturn("MySQL");
        var database=mock(Statement.class);var schema=mock(ResultSet.class);when(connection.createStatement()).thenReturn(database);
        when(database.executeQuery("SELECT DATABASE()")).thenReturn(schema);when(schema.next()).thenReturn(true);when(schema.getString(1)).thenReturn("synthetic_proof");
        var acquire=mock(PreparedStatement.class);var acquired=mock(ResultSet.class);when(connection.prepareStatement("SELECT GET_LOCK(?,0)")).thenReturn(acquire);
        when(acquire.executeQuery()).thenReturn(acquired);when(acquired.next()).thenReturn(true);when(acquired.getInt(1)).thenReturn(1);
        var release=mock(PreparedStatement.class);var released=mock(ResultSet.class);when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenReturn(release);
        when(release.executeQuery()).thenReturn(released);when(released.next()).thenReturn(true);when(released.getInt(1)).thenReturn(1);
        var owner=new HostProvisionOwner(source);owner.acquire();return new Fixture(owner,connection,release,released);
    }
    @Test void confirmedReleaseUsesAcquiringConnectionThenReturnsIt()throws Exception{
        var f=fixture();f.owner.close();
        var order=inOrder(f.connection,f.release);order.verify(f.connection).prepareStatement("SELECT RELEASE_LOCK(?)");
        order.verify(f.release).executeQuery();order.verify(f.connection).close();
        verify(f.connection,never()).abort(any());verify(f.release).setString(1,"easyshell:provision:synthetic_proof");
    }
    @Test void uncertainReleaseAbortsInsteadOfReturningToPool()throws Exception{
        for(String mode:new String[]{"zero","null","throw"}){
            var f=fixture();
            if(mode.equals("throw"))when(f.release.executeQuery()).thenThrow(new SQLException("synthetic release fault"));
            else {when(f.released.getInt(1)).thenReturn(0);when(f.released.wasNull()).thenReturn(mode.equals("null"));}
            f.owner.close();verify(f.connection).abort(any());verify(f.connection,never()).close();
        }
    }
    @Test void abortFailureRetainsQuarantinedConnectionAndReportsFailure()throws Exception{
        var f=fixture();when(f.released.getInt(1)).thenReturn(0);doThrow(new SQLException("synthetic abort fault")).when(f.connection).abort(any());
        assertThatThrownBy(f.owner::close).hasMessage("Provision connection retained: abort/release uncertain");
        verify(f.connection,never()).close();
    }
}
