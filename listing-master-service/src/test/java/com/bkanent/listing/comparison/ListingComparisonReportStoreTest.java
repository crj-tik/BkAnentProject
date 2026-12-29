package com.bkanent.listing.comparison;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.listing.ListingMoney;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingSnapshotFactory;
import com.bkanent.common.listing.ListingSnapshotFacts;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.listing.comparison.config.ListingComparisonProperties;
import com.bkanent.listing.comparison.model.ListingComparisonReportResponse;
import com.bkanent.listing.comparison.model.ListingComparisonRow;
import com.bkanent.listing.comparison.model.ListingComparisonStoredReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ListingComparisonReportStoreTest {
    @TempDir Path directory;

    @Test
    void cachesOwnerBoundReportsAndLoadsThemAfterRestart() throws Exception {
        ListingComparisonReportStore store = store();
        store.initialize();

        List<ListingSourceSnapshot> sources = List.of(snapshot("legacy-local", "101", "r1"),
                snapshot("provider-a", "101", "rev-1"));
        String sourceHash = ListingComparisonFingerprint.sourceVersionHash(sources);
        var first = report("b".repeat(32), sources);
        var saved = store.createIfAbsent("7", "c".repeat(64), sourceHash, first);
        var duplicate = store.createIfAbsent("7", "c".repeat(64), sourceHash, report("d".repeat(32), sources));

        assertEquals(first.reportId(), saved.reportId());
        assertEquals(first.reportId(), duplicate.reportId());
        try (var files = Files.list(directory)) {
            assertEquals(1, files.filter(path -> path.getFileName().toString().endsWith(".listing.json")).count());
        }
        assertTrue(new String(store.loadPdf(first.reportId(), "7").getContentAsByteArray(), StandardCharsets.ISO_8859_1)
                .startsWith("%PDF-1.4"));
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                assertThrows(AuthzException.class, () -> store.findOwned(first.reportId(), "8")).code());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                assertThrows(AuthzException.class, () -> store.loadPdf(first.reportId(), "8")).code());
        ListingComparisonReportStore restarted = store();
        restarted.initialize();
        assertEquals(first.reportId(), restarted.findOwned(first.reportId(), "7").reportId());
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                assertThrows(AuthzException.class, () -> restarted.findOwned(first.reportId(), "8")).code());
    }

    @Test
    void generationOperationIndexDoesNotReplaceOriginalComputationCacheOrAnotherExplicitInstance() throws Exception{
        var store=store();store.initialize();
        var sources=List.of(snapshot("legacy-local","101","r1"),snapshot("legacy-local","102","r2"));
        String sourceHash=ListingComparisonFingerprint.sourceVersionHash(sources),cache="a".repeat(64),operationHash="b".repeat(64);
        var first=store.createIfAbsent("7",cache,sourceHash,report("1".repeat(32),sources));
        var generated=withPrevious(report("2".repeat(32),sources),first.reportId());
        var second=withPrevious(report("3".repeat(32),sources),first.reportId());
        assertEquals(generated.reportId(),store.createGeneration("7","explicit-first",operationHash,cache,sourceHash,generated).reportId());
        assertEquals(generated.reportId(),store.createGeneration("7","explicit-first",operationHash,cache,sourceHash,second).reportId());
        assertEquals(second.reportId(),store.createGeneration("7","explicit-second",operationHash,cache,sourceHash,second).reportId());
        assertEquals(first.reportId(),store.createIfAbsent("7",cache,sourceHash,report("4".repeat(32),sources)).reportId());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->store.findGeneration("7","explicit-first","c".repeat(64))).code());
        assertNull(store.findGeneration("8","explicit-first",operationHash));
        var restarted=store();restarted.initialize();
        assertEquals(generated.reportId(),restarted.findGeneration("7","explicit-first",operationHash).reportId());
        assertEquals(first.reportId(),restarted.findOwned(second.reportId(),"7").previousReportId());
        assertEquals(first.reportId(),restarted.createIfAbsent("7",cache,sourceHash,report("4".repeat(32),sources)).reportId());
    }
    @Test
    void interruptedSameProcessAndUnsupportedAtomicMoveNeverExposePartialOrDuplicateReport()throws Exception{
        var fault=new AtomicReference<>("NONE");var store=faultStore(fault);store.initialize();
        var sources=pairSources();String sourceHash=ListingComparisonFingerprint.sourceVersionHash(sources),cache="a".repeat(64),input="b".repeat(64);
        var original=store.createIfAbsent("7",cache,sourceHash,report("1".repeat(32),sources));
        byte[] oldJson=Files.readAllBytes(metadata(original.reportId()));byte[] oldPdf=store.loadPdf(original.reportId(),"7").getContentAsByteArray();
        fault.set("UNSUPPORTED");
        var unsupported=assertThrows(IllegalStateException.class,()->store.createGeneration("7","unsupported",input,cache,sourceHash,
            generated("2".repeat(32),sources,original.reportId())));
        assertInstanceOf(AtomicMoveNotSupportedException.class,unsupported.getCause());
        assertFalse(Files.exists(metadata("2".repeat(32))));assertNull(store.findGeneration("7","unsupported",input));assertEquals(1,finalCount());
        fault.set("BEFORE");
        assertThrows(IllegalStateException.class,()->store.createGeneration("7","before",input,cache,sourceHash,
            generated("3".repeat(32),sources,original.reportId())));
        assertNull(store.findGeneration("7","before",input));assertNull(store.findOwnedOrNull("3".repeat(32),"7"));assertEquals(1,finalCount());
        var first=store.createGeneration("7","before",input,cache,sourceHash,generated("4".repeat(32),sources,original.reportId()));
        fault.set("AFTER");
        assertThrows(IllegalStateException.class,()->store.createGeneration("7","after",input,cache,sourceHash,
            generated("5".repeat(32),sources,original.reportId())));
        assertEquals(3,finalCount()); // 已原子发布但调用失败，不能因为未返回成功就新建同键报告。
        assertEquals("5".repeat(32),store.findGeneration("7","after",input).reportId());
        var replay=store.createGeneration("7","after",input,cache,sourceHash,generated("6".repeat(32),sources,original.reportId()));
        assertEquals("5".repeat(32),replay.reportId());assertEquals(3,finalCount());
        var second=store.createGeneration("7","second",input,cache,sourceHash,generated("6".repeat(32),sources,original.reportId()));
        assertEquals("6".repeat(32),second.reportId());assertNotEquals(first.reportId(),second.reportId());assertEquals(4,finalCount());
        assertThrows(AuthzException.class,()->store.createIfAbsent("8","f".repeat(64),sourceHash,report(original.reportId(),sources)));
        assertThrows(AuthzException.class,()->store.createGeneration("7","different",input,cache,sourceHash,generated(first.reportId(),sources,original.reportId())));
        assertEquals(original.reportId(),store.createIfAbsent("7",cache,sourceHash,report("7".repeat(32),sources)).reportId());
        assertArrayEquals(oldJson,Files.readAllBytes(metadata(original.reportId())));
        assertArrayEquals(oldPdf,store.loadPdf(original.reportId(),"7").getContentAsByteArray());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->store.findGeneration("7","after","c".repeat(64))).code());
        System.out.println("COMPARISON33_REAL_SAME_DIRECTORY_UNSUPPORTED_BEFORE_AFTER_SAME_PROCESS_AND_NO_OVERWRITE_OK");
    }

    @Test
    void actualChildProcessStopsBeforeAndAfterAtomicPublishAndColdStoreRecoversOneOperation()throws Exception{
        var store=store();store.initialize();var sources=pairSources();String cache="a".repeat(64),input="b".repeat(64),sourceHash=ListingComparisonFingerprint.sourceVersionHash(sources);
        // 构造真正旧格式原件（没有生成标识、条件、前版、卡片字段），随后所有恢复均只读它。
        var original=store.createIfAbsent("7",cache,sourceHash,report("1".repeat(32),sources));
        var oldJsonNode=(com.fasterxml.jackson.databind.node.ObjectNode)mapper().readTree(metadata(original.reportId()).toFile());
        oldJsonNode.remove(List.of("generationRequestId","generationInputHash"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)oldJsonNode.path("report")).remove(List.of("criteria","recommendationRef","previousReportId","cards","metricWinners","freshness"));
        mapper().writeValue(metadata(original.reportId()).toFile(),oldJsonNode);
        byte[] oldJson=Files.readAllBytes(metadata(original.reportId()));byte[] oldPdf=store.loadPdf(original.reportId(),"7").getContentAsByteArray();
        runCrashProbe("HALT_BEFORE","process-before","2".repeat(32),77);
        assertFalse(Files.exists(metadata("2".repeat(32))));assertEquals(1,finalCount());
        try(var files=Files.list(directory)){
            var abandoned=files.filter(f->f.getFileName().toString().endsWith(".listing.json.tmp")).toList();
            assertEquals(1,abandoned.size()); // 实际子进程死亡，finally 未清理已force的完整暂存文件。
            var uncommitted=mapper().readValue(abandoned.get(0).toFile(),ListingComparisonStoredReport.class);
            assertEquals("process-before",uncommitted.generationRequestId());assertEquals("2".repeat(32),uncommitted.report().reportId());
        }
        var afterBefore=store();afterBefore.initialize();assertNull(afterBefore.findGeneration("7","process-before",input));
        assertNull(afterBefore.findOwnedOrNull("2".repeat(32),"7"));assertEquals(original.reportId(),afterBefore.findOwned(original.reportId(),"7").reportId());
        assertArrayEquals(oldJson,Files.readAllBytes(metadata(original.reportId())));
        assertArrayEquals(oldPdf,afterBefore.loadPdf(original.reportId(),"7").getContentAsByteArray());
        var recoveredBefore=afterBefore.createGeneration("7","process-before",input,cache,sourceHash,generated("3".repeat(32),sources,original.reportId()));
        assertEquals("3".repeat(32),recoveredBefore.reportId());assertEquals(2,finalCount());
        runCrashProbe("HALT_AFTER","process-after","4".repeat(32),78);
        assertTrue(Files.exists(metadata("4".repeat(32))));assertEquals(3,finalCount());
        var persisted=Files.readAllBytes(metadata("4".repeat(32)));
        var cold=store();cold.initialize();
        var recoveredAfter=cold.createGeneration("7","process-after",input,cache,sourceHash,generated("5".repeat(32),sources,original.reportId()));
        assertEquals("4".repeat(32),recoveredAfter.reportId());assertEquals(3,finalCount());assertEquals(original.reportId(),recoveredAfter.previousReportId());
        assertEquals(generated("4".repeat(32),sources,original.reportId()).criteria(),recoveredAfter.criteria());
        assertEquals(sourceHash,ListingComparisonFingerprint.sourceVersionHash(recoveredAfter.sources()));
        assertNull(cold.findGeneration("8","process-after",input));assertThrows(AuthzException.class,()->cold.findOwned(recoveredAfter.reportId(),"8"));
        assertEquals("4".repeat(32),cold.findGeneration("7","process-after",input).reportId());
        var independent=cold.createGeneration("7","independent",input,cache,sourceHash,generated("5".repeat(32),sources,recoveredAfter.reportId()));
        assertEquals("5".repeat(32),independent.reportId());assertEquals(recoveredAfter.reportId(),independent.previousReportId());
        assertEquals(4,finalCount());assertArrayEquals(persisted,Files.readAllBytes(metadata(recoveredAfter.reportId())));
        var again=store();again.initialize();assertEquals(recoveredAfter.reportId(),again.findGeneration("7","process-after",input).reportId());
        assertEquals(independent.reportId(),again.findGeneration("7","independent",input).reportId());
        assertEquals(original.reportId(),again.createIfAbsent("7",cache,sourceHash,report("8".repeat(32),sources)).reportId());
        assertArrayEquals(oldJson,Files.readAllBytes(metadata(original.reportId())));assertArrayEquals(oldPdf,again.loadPdf(original.reportId(),"7").getContentAsByteArray());
        System.out.println("COMPARISON33_ACTUAL_CHILD_HALT_BEFORE_AFTER_ATOMIC_MOVE_COLD_SAME_KEY_OLD_JSON_PDF_CRITERIA_CHAIN_OK");
    }

    @Test
    void coldLoadingRejectsDanglingForeignAndDuplicateGenerationFactsWithoutChangingOldFiles()throws Exception{
        var originalStore=store();originalStore.initialize();var sources=pairSources();String cache="a".repeat(64),input="b".repeat(64),sourceHash=ListingComparisonFingerprint.sourceVersionHash(sources);
        var original=originalStore.createIfAbsent("7",cache,sourceHash,report("1".repeat(32),sources));
        byte[] old=Files.readAllBytes(metadata(original.reportId()));
        // 仅测试冲突磁盘元数据；有效原版须继续可读，不能猜哪一个操作或异主前版成功。
        writeFixture("7","dangling",input,cache,sourceHash,generated("2".repeat(32),sources,"f".repeat(32)));
        writeFixture("8","foreign",input,cache,sourceHash,generated("3".repeat(32),sources,original.reportId()));
        writeFixture("7","duplicate",input,cache,sourceHash,generated("4".repeat(32),sources,original.reportId()));
        writeFixture("7","duplicate",input,cache,sourceHash,generated("5".repeat(32),sources,original.reportId()));
        writeFixture("7","child-of-conflict",input,cache,sourceHash,generated("6".repeat(32),sources,"4".repeat(32)));
        var cold=store();cold.initialize();
        for(String id:List.of("2","4","5","6"))assertNull(cold.findOwnedOrNull(id.repeat(32),"7"));assertNull(cold.findOwnedOrNull("3".repeat(32),"8"));
        for(String key:List.of("dangling","duplicate","child-of-conflict"))assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->cold.findGeneration("7",key,input)).code());
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->cold.findGeneration("8","foreign",input)).code());
        assertEquals(original.reportId(),cold.findOwned(original.reportId(),"7").reportId());assertArrayEquals(old,Files.readAllBytes(metadata(original.reportId())));assertEquals(6,finalCount());
        System.out.println("COMPARISON33_COLD_INVALID_LINEAGE_DUPLICATE_OPERATION_FAIL_CLOSED_OLD_READ_OK");
    }
    private void writeFixture(String actor,String key,String input,String cache,String sourceHash,ListingComparisonReportResponse report)throws Exception{
        mapper().writeValue(metadata(report.reportId()).toFile(),new ListingComparisonStoredReport(actor,cache,sourceHash,report,report.createdAt(),key,input));
    }
    private ListingComparisonReportStore faultStore(AtomicReference<String> fault){
        var props=new ListingComparisonProperties();props.setStorageDir(directory.toString());
        return ListingComparisonPublicationFaultFixture.create(mapper(),props,new ListingComparisonPdfService(),fault);
    }
    private void runCrashProbe(String mode,String key,String reportId,int exit)throws Exception{
        String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
        String cp=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        var log=directory.resolve(key+".child.log");var args=directory.resolve(key+".child.args");
        // 参数文件避免 Windows 命令行长度限制；只在本测试独立子JVM退出。
        Files.writeString(args,String.join("\n",List.of("-XX:ActiveProcessorCount=2","-Dcomparison33.crashProbe=true","-cp",quoteArg(cp),CrashProbe.class.getName(),
            quoteArg(directory.toString()),mode,key,reportId)));
        var process=new ProcessBuilder(java,"@"+args).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try{assertTrue(process.waitFor(45,TimeUnit.SECONDS));assertEquals(exit,process.exitValue(),Files.readString(log));}
        finally{if(process.isAlive())process.destroyForcibly();}
    }
    private static String quoteArg(String s){return "\""+s.replace("\\","\\\\").replace("\"","\\\"")+"\"";}
    /** 仅本地测试子JVM执行，实际发布边界退出码77/78。 */
    public static final class CrashProbe {
        public static void main(String[] args)throws Exception{
            if(!Boolean.getBoolean("comparison33.crashProbe")||args.length!=4)throw new IllegalArgumentException();
            var helper=new ListingComparisonReportStoreTest();helper.directory=Path.of(args[0]);
            var store=helper.faultStore(new AtomicReference<>(args[1]));store.initialize();var sources=helper.pairSources();
            store.createGeneration("7",args[2],"b".repeat(64),"a".repeat(64),ListingComparisonFingerprint.sourceVersionHash(sources),
                helper.generated(args[3],sources,"1".repeat(32)));
            throw new IllegalStateException("预期发布中断没有发生");
        }
    }
    private long finalCount()throws IOException{try(var files=Files.list(directory)){return files.filter(f->f.toString().endsWith(".listing.json")).count();}}
    private Path metadata(String id){return directory.resolve(id+".listing.json");}
    private ObjectMapper mapper(){return new ObjectMapper().findAndRegisterModules();}
    private List<ListingSourceSnapshot> pairSources(){return List.of(snapshot("legacy-local","101","r1"),snapshot("legacy-local","102","r2"));}
    private ListingComparisonReportResponse generated(String id,List<ListingSourceSnapshot> sources,String prior){
        var report=report(id,sources);var criteria=mapper().createObjectNode().put("budgetUpperYuan","3500000");criteria.putArray("regionRefs").add("440106");
        var recommendation=mapper().createObjectNode().put("artifactId","rec-00000000-0000-4000-8000-000000000001").put("version",1);
        return new ListingComparisonReportResponse(id,report.contractVersion(),report.rulesVersion(),report.createdAt(),report.dataMode(),sources,report.rows(),report.metrics(),report.comparisonTableMarkdown(),report.conclusion(),report.pdfDownloadPath(),report.cards(),report.metricWinners(),criteria,recommendation,null,prior);
    }
    private ListingComparisonReportResponse withPrevious(ListingComparisonReportResponse report,String prior){
        return new ListingComparisonReportResponse(report.reportId(),report.contractVersion(),report.rulesVersion(),report.createdAt(),
            report.dataMode(),report.sources(),report.rows(),report.metrics(),report.comparisonTableMarkdown(),report.conclusion(),
            report.pdfDownloadPath(),report.cards(),report.metricWinners(),report.criteria(),report.recommendationRef(),null,prior);
    }

    private ListingComparisonReportStore store() {
        var properties = new ListingComparisonProperties();
        properties.setStorageDir(directory.toString());
        return new ListingComparisonReportStore(new ObjectMapper().findAndRegisterModules(), properties,
                new ListingComparisonPdfService());
    }

    private ListingComparisonReportResponse report(String reportId, List<ListingSourceSnapshot> sources) {
        return new ListingComparisonReportResponse(reportId, "domain-parallel-v1", "listing-comparison-v1",
                Instant.parse("2026-10-27T00:00:00Z"), ListingDataMode.UNKNOWN, sources,
                List.of(new ListingComparisonRow(sources.get(0).listingRef(), "测试房源", Map.of("unitPrice", "32000"))),
                List.of(), "| comparison |", "未知来源", "/listings/comparisons/" + reportId + "/pdf");
    }

    private ListingSourceSnapshot snapshot(String system, String id, String revision) {
        return ListingSnapshotFactory.create(new ListingRef(system, id), revision,
                Instant.parse("2026-10-27T00:00:00Z"), ListingDataMode.UNKNOWN, "dataset-v1",
                new ListingSnapshotFacts("测试房源", "100", new ListingMoney("3200000", "CNY",
                        ListingMoney.Unit.YUAN), Map.of(), List.of()));
    }
}
