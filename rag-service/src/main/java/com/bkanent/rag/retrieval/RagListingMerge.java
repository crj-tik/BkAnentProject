package com.bkanent.rag.retrieval;

import com.bkanent.rag.retrieval.RagHitVisibility.Routes;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class RagListingMerge {
    static Routes merge(List<Routes> checked) {
        if (checked.size() == 1) return checked.get(0);
        return new Routes(route(checked, Routes::keywords), route(checked, Routes::vectors));
    }

    private static List<RecallHit> route(List<Routes> checked, Function<Routes, List<RecallHit>> select) {
        var ordered = new LinkedHashMap<String, RecallHit>();
        for (var hit : select.apply(checked.get(0))) add(ordered, hit);
        var factors = checked.stream().skip(1).map(select).map(List::iterator).toList();
        // 只对已过账本的流轮转，重复项不消耗名次，保留首次入选分支的原分。
        while (factors.stream().anyMatch(Iterator::hasNext)) {
            for (var factor : factors) {
                while (factor.hasNext()) {
                    if (add(ordered, factor.next())) break;
                }
            }
        }
        return List.copyOf(ordered.values());
    }

    private static boolean add(Map<String, RecallHit> ordered, RecallHit hit) {
        var previous = ordered.putIfAbsent(hit.candidate().documentId(), hit);
        if (previous == null) return true;
        RrfFusion.requireCompatible(previous, hit);
        return false;
    }
}
