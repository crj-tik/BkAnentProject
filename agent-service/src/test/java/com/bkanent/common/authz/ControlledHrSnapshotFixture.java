package com.bkanent.common.authz;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
/** H2仅用于控制事务读回及原件映射的等价性，实际MySQL强制只读由原生环境单独验。 */
public final class ControlledHrSnapshotFixture {
    private ControlledHrSnapshotFixture(){}
    public static HrHandoffReadSnapshot h2(DataSource dataSource){
        return new HrHandoffReadSnapshot(dataSource,3,new DataSourceTransactionManager(dataSource));
    }
}
