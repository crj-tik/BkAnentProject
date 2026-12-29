package com.bkanent.listing.comparison;

import com.bkanent.listing.comparison.config.ListingComparisonProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** 仅测试注入：实际移动前后模拟失败，子JVM模式验证真正进程退出，不可停止普通测试进程。 */
public final class ListingComparisonPublicationFaultFixture {
    private ListingComparisonPublicationFaultFixture(){}
    public static ListingComparisonReportStore create(ObjectMapper mapper,ListingComparisonProperties props,
            ListingComparisonPdfService pdf,AtomicReference<String> fault){
        return new ListingComparisonReportStore(mapper,props,pdf){
            @Override protected void publishAtomically(Path temp,Path target)throws IOException{
                assertEquals(Path.of(props.getStorageDir()).toAbsolutePath().normalize(),temp.getParent());
                assertEquals(temp.getParent(),target.getParent());assertTrue(Files.exists(temp));assertFalse(Files.exists(target));
                String mode=fault.getAndSet("NONE");
                if("UNSUPPORTED".equals(mode))throw new AtomicMoveNotSupportedException(temp.toString(),target.toString(),"受控不支持原子移动");
                if("BEFORE".equals(mode))throw new IOException("受控发布前中断");
                if("HALT_BEFORE".equals(mode))haltProbe(77);
                super.publishAtomically(temp,target);
                assertTrue(Files.exists(target));assertFalse(Files.exists(temp));
                if("AFTER".equals(mode))throw new IOException("受控发布后丢失返回");
                if("HALT_AFTER".equals(mode))haltProbe(78);
            }
        };
    }
    private static void haltProbe(int code){
        if(!Boolean.getBoolean("comparison33.crashProbe"))throw new IllegalStateException("不允许退出普通测试进程");
        Runtime.getRuntime().halt(code);
    }
}
