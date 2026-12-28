package com.bkanent.rag.evaluation;

import com.bkanent.common.rag.RagCandidate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static com.bkanent.rag.evaluation.RagLiveBusiness.*;
import static com.bkanent.rag.evaluation.RagOfflineScore.Stage;

/** 仅在持有正式记录的受控环境运行。输出统计供复核，不签发放行结论。 */
class RagLiveReviewIT {
    @Test
    void verifyRecordedEvidence(@TempDir Path work) throws Exception {
        var data = work.resolve("data");
        RagDataset.main(new String[]{data.toString(), "dev"});
        var file = Path.of(System.getProperty("rag.live.snapshot")).toRealPath();
        String pinned = System.getProperty("rag.live.snapshotSha");
        require(digest(file).equals(pinned), "snapshotDigest");
        var snapshot = RagLiveReview.read(file);
        var review = new RagLiveReview(data);
        var summary = review.review(snapshot, System.getProperty("rag.live.environmentSha"),
                System.getProperty("rag.live.executionSha"));
        var queries = JSON.readValue(data.resolve("dev/queries.json").toFile(), Query[].class);
        var receipts = file.resolveSibling("agent").toRealPath();
        for (var round : snapshot.rounds()) {
            for (int i = 0; i < queries.length; i++) {
                var trace = round.traces().get(i);
                var last = trace.calls().get(trace.calls().size() - 1);
                var key = trace.evidence().get(Stage.DOMAIN);
                var source = receipts.resolve(key + ".json").toRealPath();
                require(receipts.equals(source.getParent()), "domainReceiptPath");
                byte[] body = Files.readAllBytes(source);
                require(key.equals(digest(body)), "domainReceipt");
                List<RagCandidate> actual = domain(queries[i].request(), last.rpcId(), JSON.readTree(body));
                var claimed = round.stages().get(Stage.DOMAIN).outcomes().get(i).hits();
                require(actual.size() == claimed.size(), "domainCount");
                for (int j = 0; j < actual.size(); j++) {
                    var c = actual.get(j);
                    var hit = claimed.get(j);
                    require(c.documentId().equals(hit.documentId()) && c.projectionVersion() == hit.revision(), "domainOrder");
                }
            }
        }
        require(digest(file).equals(pinned), "snapshotChanged");
        Files.write(Path.of(System.getProperty("rag.live.result")), JSON.writerWithDefaultPrettyPrinter()
                .writeValueAsBytes(Map.of("status", "REVIEW_REQUIRED", "authorized", false, "snapshotSha", pinned,
                        "normalQueries", 480, "stageComparisons", 8, "physicalMeasurements", summary)),
                StandardOpenOption.CREATE_NEW);
    }
}
