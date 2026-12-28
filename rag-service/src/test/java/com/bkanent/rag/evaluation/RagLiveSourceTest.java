package com.bkanent.rag.evaluation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static com.bkanent.rag.evaluation.RagDataset.*;
import static org.junit.jupiter.api.Assertions.*;

class RagLiveSourceTest {
    @Test void separateSourceRetainsNullsAndOneYuanCases() throws Exception {
        var rows = RagLiveSourceIT.rows();
        assertEquals("c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc", digest(JSON.writeValueAsBytes(rows)));
        assertEquals(120, rows.stream().map(RagLiveSourceIT.Row::id).distinct().count());
        assertEquals(10, rows.stream().filter(r -> r.operation().equals("DELETE") && r.fields().isEmpty()).count());
        assertEquals(5, rows.stream().filter(r -> r.fields().getOrDefault("totalPrice", "").endsWith(".0001")).count());
        assertTrue(rows.stream().noneMatch(r -> r.fields().containsKey("ocrStatus") || r.fields().containsKey("grades")));
        assertNull(rows.get(2).fields().get("traffic"));
    }

    @Test void changedNegativeSubjectIsRejectedEvenIfAlsoForbidden(@TempDir Path tmp) throws Exception {
        var data = tmp.resolve("dev-only");
        RagDataset.main(new String[]{data.toString(), "dev"});
        var dev = data.resolve("dev");
        assertEquals(RagLiveSourceIT.DEV, digest(dev.resolve("manifest.json")));
        var homes = new HashMap<String, Listing>();
        for (var home : JSON.readValue(dev.resolve("listings.json").toFile(), Listing[].class)) {
            homes.put(home.documentId(), home);
        }
        var questions = JSON.readValue(dev.resolve("queries.json").toFile(), Query[].class);
        assertEquals(20, RagLiveSourceIT.answers(questions, homes).size());
        for (int i = 0; i < questions.length; i++) {
            var q = questions[i];
            if (!"dev-access-0".equals(q.request().requestId())) continue;
            var other = new Evidence(q.forbidden().get(1), "交通", null, "FORBIDDEN");
            questions[i] = new Query(q.family(), q.subtype(), q.actor(), q.request(), q.expected(), q.required(),
                    q.preferences(), List.of(other), q.grades(), q.forbidden());
            assertThrows(AssertionError.class, () -> RagLiveSourceIT.answers(questions, homes));
            return;
        }
        fail("缺少开发组第一个排除样本");
    }
}
