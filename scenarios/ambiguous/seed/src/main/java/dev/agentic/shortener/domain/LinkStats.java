package dev.agentic.shortener.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public record LinkStats(String code, long totalClicks, Map<LocalDate, Long> clicksByDay, List<ReferrerCount> topReferrers) {

    public record ReferrerCount(String referrer, long clicks) {}
}
