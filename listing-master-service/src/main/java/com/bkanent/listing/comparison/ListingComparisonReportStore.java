package com.bkanent.listing.comparison;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.listing.comparison.config.ListingComparisonProperties;
import com.bkanent.listing.comparison.model.ListingComparisonReportResponse;
import com.bkanent.listing.comparison.model.ListingComparisonStoredReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Persists owner-bound Listing comparison reports and their generated PDFs. */
@Service
public class ListingComparisonReportStore {
    private static final Logger log = LoggerFactory.getLogger(ListingComparisonReportStore.class);

    private final ObjectMapper objectMapper;
    private final ListingComparisonProperties properties;
    private final ListingComparisonPdfService pdfService;
    private final Map<String, ListingComparisonStoredReport> byOwnerAndKey = new ConcurrentHashMap<>();
    private final Map<String, ListingComparisonStoredReport> byGeneration = new ConcurrentHashMap<>();
    private final Set<String> conflictingGenerations=ConcurrentHashMap.newKeySet();
    private final Map<String, ListingComparisonStoredReport> byReportId = new ConcurrentHashMap<>();
    // 单实例目录内发布结果不确定时，下一次读取或写入必须先恢复已原子发布的最终文件。
    private boolean recoveryRequired;
    public ListingComparisonReportStore(ObjectMapper objectMapper, ListingComparisonProperties properties,
                                        ListingComparisonPdfService pdfService) {
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.pdfService = pdfService;
    }

    @PostConstruct
    public synchronized void initialize() {
        try {
            Files.createDirectories(directory());
            recoveryRequired=true;
            recoverIfRequired();
            log.info("房源比较报告存储已初始化，已加载报告={}", byReportId.size());
        } catch (IOException failure) {
            throw new IllegalStateException("初始化房源比较报告存储失败", failure);
        }
    }

    public synchronized ListingComparisonReportResponse createIfAbsent(
            String ownerActorId, String cacheKey, String sourceVersionHash,
            ListingComparisonReportResponse candidate) {
        if (!validActor(ownerActorId) || !hash(cacheKey) || !hash(sourceVersionHash)
                || candidate == null || candidate.previousReportId()!=null || !validReportId(candidate.reportId())
                || !sourceVersionHash.equals(ListingComparisonFingerprint.sourceVersionHash(candidate.sources()))) {
            throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        recoverIfRequired();
        String ownerKey = ownerActorId + ":" + cacheKey;
        ListingComparisonStoredReport existing = byOwnerAndKey.get(ownerKey);
        if (existing != null) return existing.report();

        ListingComparisonStoredReport stored = new ListingComparisonStoredReport(ownerActorId, cacheKey,
                sourceVersionHash, candidate, candidate.createdAt());
        if(!validStored(stored)||byReportId.containsKey(candidate.reportId()))throw conflict();
        writeMetadata(stored);
        byOwnerAndKey.put(ownerKey, stored);
        byReportId.put(candidate.reportId(), stored);
        recoveryRequired=false;
        return candidate;
    }

    /** 生成操作按本人和固定请求号去重，事实缓存键不能吞掉另一次明确操作。 */
    public synchronized ListingComparisonReportResponse findGeneration(String owner,String requestId,String inputHash){
        if(!validActor(owner)||!validGeneration(requestId)||!hash(inputHash))throw conflict();
        recoverIfRequired();
        if(conflictingGenerations.contains(owner+":"+requestId))throw conflict();
        var existing=byGeneration.get(owner+":"+requestId);
        if(existing==null)return null;
        if(!validStored(existing)||!inputHash.equals(existing.generationInputHash()))throw conflict();
        return existing.report();
    }

    public synchronized ListingComparisonReportResponse createGeneration(String owner,String requestId,String inputHash,
            String cacheKey,String sourceHash,ListingComparisonReportResponse candidate){
        var existing=findGeneration(owner,requestId,inputHash);
        if(existing!=null)return existing;
        var stored=new ListingComparisonStoredReport(owner,cacheKey,sourceHash,candidate,
            candidate==null?null:candidate.createdAt(),requestId,inputHash);
        if(!validStored(stored)||byReportId.containsKey(candidate.reportId()))throw conflict();
        var previous=findOwned(candidate.previousReportId(),owner);
        if(!sameSources(previous,candidate))throw conflict();
        // 复用原原子写入，先持久化独立实例，再建立操作回执索引；不覆盖事实缓存对应的首次报告。
        writeMetadata(stored);
        byReportId.put(candidate.reportId(),stored);
        byGeneration.put(owner+":"+requestId,stored);
        recoveryRequired=false;
        return candidate;
    }

    public synchronized ListingComparisonReportResponse findOwned(String reportId, String actorId) {
        recoverIfRequired();
        ListingComparisonStoredReport stored = byReportId.get(reportId);
        if (stored == null || !validStored(stored) || !stored.ownerActorId().equals(actorId)) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        return stored.report();
    }

    /**
     * 跨服务关联核验用的归属探测：报告缺失、格式非法或非本人所有时返回 null，不抛出也不区分原因，
     * 与 findOwned 的语义差异是刻意为之（attach 核验只关心“当前经纪人是否可读”，不泄露报告存在性）。
     */
    public synchronized ListingComparisonReportResponse findOwnedOrNull(String reportId, String actorId) {
        if (reportId == null || !validReportId(reportId) || actorId == null || !validActor(actorId)) {
            return null;
        }
        recoverIfRequired();
        ListingComparisonStoredReport stored = byReportId.get(reportId);
        if (stored == null || !validStored(stored) || !stored.ownerActorId().equals(actorId)) {
            return null;
        }
        return stored.report();
    }

    public synchronized Resource loadPdf(String reportId, String actorId) {
        ListingComparisonReportResponse report = findOwned(reportId, actorId);
        Path pdf = safeResolve(reportId + ".pdf");
        if (!Files.exists(pdf)) {
            try {
                Files.write(pdf, pdfService.generate(report));
            } catch (IOException failure) {
                throw new IllegalStateException("写入房源比较 PDF 失败", failure);
            }
        }
        return new FileSystemResource(pdf);
    }

    private void recoverIfRequired() {
        if(!recoveryRequired)return;
        try{
            // 同一监视器内完成恢复；未成功恢复时保持门禁，不用残缺的内存索引继续生成。
            loadListingReports();
            recoveryRequired=false;
        }catch(IOException failure){
            throw new IllegalStateException("恢复房源比较报告存储失败",failure);
        }
    }

    private void loadListingReports() throws IOException {
        Map<String,ListingComparisonStoredReport> admitted=new HashMap<>();
        Map<String,String> generationIds=new HashMap<>();
        Set<String> conflicts=new HashSet<>();
        // 暂存文件即使是完整JSON也不是已发布报告；恢复只认原子发布的最终文件名。
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory(), "*.listing.json")) {
            for (Path file : stream) {
                try {
                    if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                    ListingComparisonStoredReport stored = objectMapper.readValue(file.toFile(), ListingComparisonStoredReport.class);
                    if (!validStored(stored)||!file.getFileName().toString().equals(stored.report().reportId()+".listing.json")) {
                        if(stored!=null&&validActor(stored.ownerActorId())&&validGeneration(stored.generationRequestId()))
                            conflicts.add(generationKey(stored));
                        log.warn("忽略无效房源比较元数据，file={}", file.getFileName());
                        continue;
                    }
                    admitted.put(stored.report().reportId(),stored);
                    if(stored.generationRequestId()!=null){
                        String key=generationKey(stored);
                        var duplicate=generationIds.putIfAbsent(key,stored.report().reportId());
                        if(duplicate!=null&&!duplicate.equals(stored.report().reportId()))conflicts.add(key);
                    }
                } catch (RuntimeException | IOException malformed) {
                    log.warn("忽略无法读取的房源比较元数据，file={}", file.getFileName());
                }
            }
        }
        // 先核原文件、同键冲突和前版链；不能因文件遍历顺序把缺前版、异主或重复操作当作成功实例。
        for(var stored:admitted.values())if(stored.generationRequestId()!=null&&!validLineage(stored,admitted,conflicts))
            conflicts.add(generationKey(stored));
        byOwnerAndKey.clear();byGeneration.clear();byReportId.clear();conflictingGenerations.clear();
        conflictingGenerations.addAll(conflicts);
        for(var stored:admitted.values()){
            if(stored.generationRequestId()==null)byOwnerAndKey.putIfAbsent(stored.ownerActorId()+":"+stored.cacheKey(),stored);
            else{
                if(!validLineage(stored,admitted,conflicts)){
                    conflictingGenerations.add(generationKey(stored));
                    log.warn("忽略无法核实生成操作或前版关系的房源比较元数据，file={}",stored.report().reportId()+".listing.json");
                    continue;
                }
                byGeneration.put(generationKey(stored),stored);
            }
            byReportId.put(stored.report().reportId(),stored);
        }
    }
    private static String generationKey(ListingComparisonStoredReport stored){return stored.ownerActorId()+":"+stored.generationRequestId();}
    private static boolean sameSources(ListingComparisonReportResponse previous,ListingComparisonReportResponse next){
        return previous.sources().stream().map(com.bkanent.common.listing.ListingSourceSnapshot::listingRef).toList()
            .equals(next.sources().stream().map(com.bkanent.common.listing.ListingSourceSnapshot::listingRef).toList());
    }
    private static boolean validLineage(ListingComparisonStoredReport current,Map<String,ListingComparisonStoredReport> admitted,Set<String> conflicts){
        Set<String> visited=new HashSet<>();
        for(var child=current;child.generationRequestId()!=null;){
            if(!visited.add(child.report().reportId())||conflicts.contains(generationKey(child)))return false;
            var previous=admitted.get(child.report().previousReportId());
            if(previous==null||!child.ownerActorId().equals(previous.ownerActorId())||!sameSources(previous.report(),child.report()))return false;
            child=previous;
        }
        return true;
    }

    private void writeMetadata(ListingComparisonStoredReport stored) {
        Path target = safeResolve(stored.report().reportId() + ".listing.json");
        // 当前配置为单写实例；已有最终文件不得被同目录 rename 覆盖。
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS))throw conflict();
        // 从准备发布直到调用方的两份内存索引就绪都保持恢复门禁，覆盖发布后索引建立前的中断。
        recoveryRequired=true;
        Path temporary=null;
        try {
            temporary=Files.createTempFile(directory(),stored.report().reportId()+".",".listing.json.tmp");
            byte[] bytes=objectMapper.writeValueAsBytes(stored);
            try(var channel=FileChannel.open(temporary,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)){
                var data=ByteBuffer.wrap(bytes);
                while(data.hasRemaining())channel.write(data);
                channel.force(true);
            }
            // 只允许实际同目录原子发布；不支持 ATOMIC_MOVE 时失败，绝不改用普通移动。
            publishAtomically(temporary,target);
        } catch (IOException | RuntimeException failure) {
            // 可能尚未发布，也可能发布成功后确认丢失；下次从最终文件恢复才决定同键结果。
            recoveryRequired=true;
            throw new IllegalStateException("写入房源比较报告元数据失败", failure);
        }finally{
            if(temporary!=null)try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
        }
    }

    /** 原子发布的唯一文件系统边界；受控故障测试可以在同一真实移动前后注入中断。 */
    protected void publishAtomically(Path temporary,Path target)throws IOException{
        Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE);
    }

    private boolean validStored(ListingComparisonStoredReport stored) {
        return stored != null && validActor(stored.ownerActorId()) && hash(stored.cacheKey())
                && hash(stored.sourceVersionHash()) && stored.report() != null
                && validReportId(stored.report().reportId()) && stored.report().createdAt() != null
                && stored.storedAt() != null
                && (stored.generationRequestId()==null
                    ?stored.generationInputHash()==null&&stored.report().previousReportId()==null
                    :validGeneration(stored.generationRequestId())&&hash(stored.generationInputHash())
                        &&validReportId(stored.report().previousReportId())&&!stored.report().reportId().equals(stored.report().previousReportId()))
                && stored.sourceVersionHash().equals(ListingComparisonFingerprint.sourceVersionHash(stored.report().sources()));
    }

    private Path directory() {
        Path path = Path.of(properties.getStorageDir()).toAbsolutePath().normalize();
        return path;
    }

    private Path safeResolve(String fileName) {
        Path root = directory();
        Path target = root.resolve(fileName).normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("Invalid report file name");
        return target;
    }

    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static boolean validGeneration(String id){return id!=null&&id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static boolean validActor(String actor) { return actor != null && actor.matches("[1-9][0-9]{0,18}"); }
    private static boolean validReportId(String reportId) { return reportId != null && reportId.matches("[0-9a-f]{32}"); }
    private static boolean hash(String value) { return value != null && value.matches("[0-9a-f]{64}"); }
}
