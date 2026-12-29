package com.bkanent.listing.comparison;

import com.bkanent.common.listing.ListingMoney;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.model.ListingComparisonFacts;
import com.bkanent.listing.comparison.model.ListingComparisonCard;
import com.bkanent.listing.comparison.model.ListingComparisonMetricWinner;
import com.bkanent.listing.comparison.model.ListingComparisonMetric;
import com.bkanent.listing.comparison.model.ListingComparisonReportResponse;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 卡片投影：从已存储报告的来源快照确定性投影出 cards 与 metricWinners。
 * 与 rows/metrics 同源（同一 sources、同一规则版本），不引入独立计算；
 * 在服务读取边界调用、从不写入存储，存量旧报告自动获得卡片视图。
 */
final class ListingComparisonCardProjection {

    private ListingComparisonCardProjection() { }

    /** 指标键：与既有 metrics 名称一致；面积最大来自结论的确定性计算。 */
    static final String LOWEST_TOTAL_PRICE = "lowestTotalPriceCny";
    static final String HIGHEST_TOTAL_PRICE = "highestTotalPriceCny";
    static final String LOWEST_UNIT_PRICE = "lowestUnitPriceCnyPerSquareMetre";
    static final String HIGHEST_UNIT_PRICE = "highestUnitPriceCnyPerSquareMetre";
    static final String LARGEST_AREA = "largestAreaSquareMetres";

    private record Rule(String name, Function<ListingSourceSnapshot, BigDecimal> value, boolean lowest) { }
    private static final List<Rule> RULES = List.of(
            new Rule(LOWEST_TOTAL_PRICE, ListingComparisonCardProjection::totalPriceOf, true),
            new Rule(HIGHEST_TOTAL_PRICE, ListingComparisonCardProjection::totalPriceOf, false),
            new Rule(LOWEST_UNIT_PRICE, ListingComparisonFacts::unitPriceYuan, true),
            new Rule(HIGHEST_UNIT_PRICE, ListingComparisonFacts::unitPriceYuan, false),
            new Rule(LARGEST_AREA, ListingComparisonCardProjection::areaOf, false));

    /** 原四项 metrics 与卡片徽标采用唯一规则；面积最大仍沿用既有徽标/结论契约。 */
    static List<ListingComparisonMetric> metrics(List<ListingSourceSnapshot> sources) {
        return RULES.stream().filter(rule -> !LARGEST_AREA.equals(rule.name())).map(rule -> {
            BigDecimal best = best(sources, rule);
            return new ListingComparisonMetric(rule.name(), best == null ? "未知" : best.stripTrailingZeros().toPlainString());
        }).toList();
    }

    static ListingComparisonReportResponse fill(ListingComparisonReportResponse report) {
        List<ListingSourceSnapshot> sources = report.sources();
        List<List<String>> highlights = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) highlights.add(new ArrayList<>());
        List<ListingComparisonMetricWinner> winners = new ArrayList<>();

        for (Rule rule : RULES) collect(sources, rule, highlights, winners);

        List<ListingComparisonCard> cards = new ArrayList<>(sources.size());
        for (int i = 0; i < sources.size(); i++) {
            ListingSourceSnapshot source = sources.get(i);
            BigDecimal unitPrice = ListingComparisonFacts.unitPriceYuan(source);
            cards.add(new ListingComparisonCard(
                    source.listingRef(), source.revision(), source.contentHash(),
                    source.facts().title(),
                    source.facts().totalPrice(),
                    source.facts().areaSquareMetres(),
                    unitPrice == null ? null : unitPrice.toPlainString(),
                    source.facts().attributes(),
                    source.facts().unknownFields(),
                    highlights.get(i)));
        }
        return new ListingComparisonReportResponse(report.reportId(), report.contractVersion(),
                report.rulesVersion(), report.createdAt(), report.dataMode(), report.sources(),
                report.rows(), report.metrics(), report.comparisonTableMarkdown(), report.conclusion(),
                report.pdfDownloadPath(), cards, winners, report.criteria(), report.recommendationRef(), report.freshness(), report.previousReportId());
    }

    private static BigDecimal best(List<ListingSourceSnapshot> sources, Rule rule) {
        BigDecimal best = null;
        for (ListingSourceSnapshot source : sources) {
            BigDecimal current = rule.value().apply(source);
            if (current == null) continue;
            if (best == null || (rule.lowest() ? current.compareTo(best) < 0 : current.compareTo(best) > 0)) {
                best = current;
            }
        }
        return best;
    }

    /** 缺值房源不参与；并列时每个胜出房源都获得同一指标的徽标及记录。 */
    private static void collect(List<ListingSourceSnapshot> sources, Rule rule,
                                List<List<String>> highlights, List<ListingComparisonMetricWinner> winners) {
        BigDecimal best = best(sources, rule);
        if (best == null) return;
        for (int i = 0; i < sources.size(); i++) {
            ListingSourceSnapshot source = sources.get(i);
            BigDecimal current = rule.value().apply(source);
            if (current != null && current.compareTo(best) == 0) {
                highlights.get(i).add(rule.name());
                winners.add(new ListingComparisonMetricWinner(rule.name(), source.listingRef(),
                        best.stripTrailingZeros().toPlainString()));
            }
        }
    }

    static BigDecimal totalPriceOf(ListingSourceSnapshot source) {
        ListingMoney money = source.facts().totalPrice();
        if (money == null || money.unit() != ListingMoney.Unit.YUAN || !"CNY".equals(money.currency())) return null;
        return new BigDecimal(money.amount());
    }

    private static BigDecimal areaOf(ListingSourceSnapshot source) {
        return source.facts().areaSquareMetres() == null ? null : new BigDecimal(source.facts().areaSquareMetres());
    }
}
