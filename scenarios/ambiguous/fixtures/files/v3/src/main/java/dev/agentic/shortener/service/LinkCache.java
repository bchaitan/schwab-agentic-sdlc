package dev.agentic.shortener.service;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.Link;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Bounded LRU of recently resolved links. Lets hot links keep redirecting
 * through a short database outage; entries are evicted on delete so a deleted
 * link never resurrects from cache.
 */
@Component
public class LinkCache {

    private final int maxSize;
    private final Map<String, Link> lru;

    public LinkCache(ShortenerProperties props) {
        this.maxSize = props.linkCacheSize();
        this.lru = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Link> eldest) {
                return size() > maxSize;
            }
        };
    }

    public synchronized void put(Link link) {
        if (maxSize > 0) lru.put(link.code(), link);
    }

    public synchronized Optional<Link> get(String code) {
        return Optional.ofNullable(lru.get(code));
    }

    public synchronized void evict(String code) {
        lru.remove(code);
    }

    public synchronized int size() {
        return lru.size();
    }
}
