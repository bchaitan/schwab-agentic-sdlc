package dev.agentic.shortener.repository;

import dev.agentic.shortener.domain.ClickEvent;
import dev.agentic.shortener.domain.Link;
import dev.agentic.shortener.domain.LinkStats;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** JDBC persistence for links and click events. All SQL uses bind parameters. */
@Repository
public class LinkRepository {

    private static final RowMapper<Link> LINK = (rs, i) -> new Link(
            rs.getString("code"), rs.getString("target_url"), rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate jdbc;

    public LinkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts a new link. Never overwrites: a code collision surfaces as
     * {@link DuplicateKeyException} so the caller can pick another code.
     */
    public void insert(Link link) throws DuplicateKeyException {
        jdbc.update("INSERT INTO links(code, target_url, created_at) VALUES (?, ?, ?)",
                link.code(), link.targetUrl(), Timestamp.from(link.createdAt()));
    }

    public Optional<Link> findByCode(String code) {
        return jdbc.query("SELECT code, target_url, created_at FROM links WHERE code = ?", LINK, code).stream().findFirst();
    }

    public boolean delete(String code) {
        jdbc.update("DELETE FROM clicks WHERE code = ?", code);
        return jdbc.update("DELETE FROM links WHERE code = ?", code) > 0;
    }

    public void recordClick(String code, Instant at, String referrer) {
        jdbc.update("INSERT INTO clicks(code, clicked_at, referrer) VALUES (?, ?, ?)", code, Timestamp.from(at), referrer);
    }

    /** Persists a batch of click events in one round trip. */
    public void recordClicks(List<ClickEvent> events) {
        jdbc.batchUpdate("INSERT INTO clicks(code, clicked_at, referrer) VALUES (?, ?, ?)", events, events.size(),
                (ps, e) -> {
                    ps.setString(1, e.code());
                    ps.setTimestamp(2, Timestamp.from(e.at()));
                    ps.setString(3, e.referrer());
                });
    }

    public LinkStats stats(String code, int topReferrers) {
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM clicks WHERE code = ?", Long.class, code);
        Map<LocalDate, Long> byDay = new LinkedHashMap<>();
        jdbc.query("SELECT CAST(clicked_at AS DATE) AS d, COUNT(*) AS n FROM clicks WHERE code = ? GROUP BY CAST(clicked_at AS DATE) ORDER BY d",
                rs -> {
                    byDay.put(rs.getDate("d").toLocalDate(), rs.getLong("n"));
                }, code);
        List<LinkStats.ReferrerCount> refs = jdbc.query(
                "SELECT referrer, COUNT(*) AS n FROM clicks WHERE code = ? AND referrer IS NOT NULL GROUP BY referrer ORDER BY n DESC, referrer LIMIT ?",
                (rs, i) -> new LinkStats.ReferrerCount(rs.getString("referrer"), rs.getLong("n")), code, topReferrers);
        return new LinkStats(code, total == null ? 0 : total, byDay, refs);
    }

    /** Readiness probe: proves the database answers a trivial query. */
    public boolean ping() {
        Integer one = jdbc.queryForObject("SELECT 1", Integer.class);
        return one != null && one == 1;
    }
}
