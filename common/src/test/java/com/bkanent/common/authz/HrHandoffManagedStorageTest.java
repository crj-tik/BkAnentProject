package com.bkanent.common.authz;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class HrHandoffManagedStorageTest {
    private static final String ID="customer-hr-case-storage-20261222-v1";
    private static final String FILE="aa97b07ad55dace146e564113ca171feddb208256a7b32ed4fbd94482976677f";
    private static final String CHECK="666bebfa5804e8eff7607c78f86d54646191e47a78dabe50e7ff23c00bb71829";
    private record Db(DataSource source,Connection con,DatabaseMetaData metadata,PreparedStatement query,ResultSet rows) { }

    private Db database() throws SQLException {
        var source=mock(DataSource.class);var con=mock(Connection.class);var metadata=mock(DatabaseMetaData.class);
        var query=mock(PreparedStatement.class);var rows=mock(ResultSet.class);
        when(source.getConnection()).thenReturn(con);when(con.getCatalog()).thenReturn("bk_customer");when(con.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");when(con.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);when(rows.next()).thenReturn(true,false);
        when(rows.getString(1)).thenReturn(ID);when(rows.getString(2)).thenReturn(FILE);when(rows.getString(3)).thenReturn(CHECK);
        return new Db(source,con,metadata,query,rows);
    }

    @Test void exactLocalManagedMigrationIsVerifiedUsingOnlySelect() throws Exception {
        Db d=database();
        HrHandoffManagedStorage.require(d.source(),HrHandoffManagedStorage.Domain.CUSTOMER);
        var statement=org.mockito.ArgumentCaptor.forClass(String.class);
        verify(d.con()).prepareStatement(statement.capture());
        assertTrue(statement.getValue().stripLeading().startsWith("SELECT "));
        verify(d.query()).setString(1,ID);verify(d.query()).executeQuery();
        verify(d.query(),never()).executeUpdate();verify(d.query(),never()).execute();
        verify(d.con(),never()).commit();verify(d.rows()).close();verify(d.con()).close();
    }

    @Test void wrongSchemaOrEngineNeverQueriesTheReceipt() throws Exception {
        Db wrong=database();when(wrong.con().getCatalog()).thenReturn("bk_listing");
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(wrong.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        verify(wrong.con(),never()).prepareStatement(anyString());
        Db h2=database();when(h2.metadata().getDatabaseProductName()).thenReturn("H2");
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(h2.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        verify(h2.con(),never()).prepareStatement(anyString());
    }

    @Test void missingDuplicateOrChangedReceiptFailsClosed() throws Exception {
        Db no=database();when(no.rows().next()).thenReturn(false);
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(no.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        Db badHash=database();when(badHash.rows().getString(2)).thenReturn("f".repeat(64));
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(badHash.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        Db badCheck=database();when(badCheck.rows().getString(3)).thenReturn("e".repeat(64));
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(badCheck.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        Db duplicate=database();when(duplicate.rows().next()).thenReturn(true,true);
        assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(duplicate.source(),HrHandoffManagedStorage.Domain.CUSTOMER));
        Db down=database();when(down.query().executeQuery()).thenThrow(new SQLException("private fixture"));
        assertFalse(assertThrows(IllegalStateException.class,()->HrHandoffManagedStorage.require(down.source(),HrHandoffManagedStorage.Domain.CUSTOMER))
                .getMessage().contains("private fixture"));
    }
}
