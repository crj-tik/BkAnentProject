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
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.Map;
import java.util.Optional;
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
    private final java.util.Set<String> conflictingGenerations=ConcurrentHashMap.newKeySet();
    private final Map<String, ListingComparisonStoredReport> byReportId = new ConcurrentHashMap<>();
    public ListingComparisonReportStore(ObjectMapper objectMapper, ListingComparisonProperties properties,
                                        ListingComparisonPdfService pdfService) {
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.pdfService = pdfService;
    }

    @PostConstruct
    public void initialize() {
        try {
            Files.createDirectories(directory());
            loadListingReports();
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
        String ownerKey = ownerActorId + ":" + cacheKey;
        ListingComparisonStoredReport existing = byOwnerAndKey.get(ownerKey);
        if (existing != null) return existing.report();

        ListingComparisonStoredReport stored = new ListingComparisonStoredReport(ownerActorId, cacheKey,
                sourceVersionHash, candidate, candidate.createdAt());
        writeMetadata(stored);
        byOwnerAndKey.put(ownerKey, stored);
        byReportId.put(candidate.reportId(), stored);
        return candidate;
    }

    /** 生成操作按本人和固定请求号去重，事实缓存键不能吞掉另一次明确操作。 */
    public ListingComparisonReportResponse findGeneration(String owner,String requestId,String inputHash){
        if(!validActor(owner)||!validGeneration(requestId)||!hash(inputHash))throw conflict();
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
        if(!previous.sources().stream().map(com.bkanent.common.listing.ListingSourceSnapshot::listingRef).toList()
                .equals(candidate.sources().stream().map(com.bkanent.common.listing.ListingSourceSnapshot::listingRef).toList()))throw conflict();
        // 复用原原子写入，先持久化独立实例，再建立操作回执索引；不覆盖事实缓存对应的首次报告。
        writeMetadata(stored);
        byReportId.put(candidate.reportId(),stored);
        byGeneration.put(owner+":"+requestId,stored);
        return candidate;
    }

    public ListingComparisonReportResponse findOwned(String reportId, String actorId) {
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
    public ListingComparisonReportResponse findOwnedOrNull(String reportId, String actorId) {
        if (reportId == null || !validReportId(reportId) || actorId == null || !validActor(actorId)) {
            return null;
        }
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

    private void loadListingReports() throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory(), "*.listing.json")) {
            for (Path file : stream) {
                try {
                    ListingComparisonStoredReport stored = objectMapper.readValue(file.toFile(), ListingComparisonStoredReport.class);
                    if (!validStored(stored)) {
                        log.warn("忽略无效房源比较元数据，file={}", file.getFileName());
                        continue;
                    }
                    if(stored.generationRequestId()==null)byOwnerAndKey.putIfAbsent(stored.ownerActorId()+":"+stored.cacheKey(),stored);
                    else{
                        String key=stored.ownerActorId()+":"+stored.generationRequestId();
                        var duplicate=byGeneration.putIfAbsent(key,stored);
                        if(duplicate!=null&&!duplicate.report().reportId().equals(stored.report().reportId())){
                            conflictingGenerations.add(key);
                            throw new IllegalStateException("重复的生成操作元数据");
                        }
                    }
                    byReportId.putIfAbsent(stored.report().reportId(), stored);
                } catch (RuntimeException | IOException malformed) {
                    log.warn("忽略无法读取的房源比较元数据，file={}", file.getFileName());
                }
            }
        }
    }

    private void writeMetadata(ListingComparisonStoredReport stored) {
        Path target = safeResolve(stored.report().reportId() + ".listing.json");
        Path temporary = safeResolve(stored.report().reportId() + ".listing.json.tmp");
        try {
            objectMapper.writeValue(temporary.toFile(), stored);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target);
            }
        } catch (IOException failure) {
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            throw new IllegalStateException("写入房源比较报告元数据失败", failure);
        }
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
