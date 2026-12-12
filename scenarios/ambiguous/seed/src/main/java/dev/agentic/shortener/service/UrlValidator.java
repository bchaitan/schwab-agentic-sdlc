package dev.agentic.shortener.service;

import dev.agentic.shortener.config.ShortenerProperties;
import dev.agentic.shortener.domain.InvalidUrlException;
import org.springframework.stereotype.Component;

import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Accepts only absolute http(s) URLs to public hosts. Rejects loopback/private
 * literals and links back to this service (redirect loops, SSRF-style probing
 * of internal hosts by anyone who follows the short link).
 */
@Component
public class UrlValidator {

    private static final Set<String> SCHEMES = Set.of("http", "https");
    private static final Pattern PRIVATE_V4 = Pattern.compile(
            "^(10\\..*|127\\..*|0\\..*|169\\.254\\..*|192\\.168\\..*|172\\.(1[6-9]|2\\d|3[01])\\..*)$");

    private final int maxLength;
    private final String ownHost;

    public UrlValidator(ShortenerProperties props) {
        this.maxLength = props.maxUrlLength();
        this.ownHost = hostOf(props.baseUrl());
    }

    public String validate(String raw) {
        if (raw == null || raw.isBlank()) throw new InvalidUrlException("url is required");
        String url = raw.trim();
        if (url.length() > maxLength) throw new InvalidUrlException("url exceeds " + maxLength + " characters");
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidUrlException("url is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!SCHEMES.contains(scheme)) throw new InvalidUrlException("only http and https URLs are allowed");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new InvalidUrlException("url must include a host");
        host = IDN.toASCII(host).toLowerCase(Locale.ROOT);
        if (uri.getUserInfo() != null) throw new InvalidUrlException("credentials in URLs are not allowed");
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")
                || PRIVATE_V4.matcher(host).matches() || host.startsWith("[")) {
            throw new InvalidUrlException("private, loopback and IP-literal v6 hosts are not allowed");
        }
        if (host.equals(ownHost)) throw new InvalidUrlException("links to this shortener are not allowed");
        return url;
    }

    private static String hostOf(String baseUrl) {
        try {
            String h = new URI(baseUrl).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException e) {
            return "";
        }
    }
}
