package dev.agentic.shortener.service;

import dev.agentic.shortener.config.ShortenerProperties;
import org.springframework.stereotype.Component;

import java.util.Random;

/** Generates base62 short codes. */
@Component
public class CodeGenerator {

    private static final char[] ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();

    private final Random random = new Random();
    private final int length;

    public CodeGenerator(ShortenerProperties props) {
        this.length = props.codeLength();
    }

    public String next() {
        char[] out = new char[length];
        for (int i = 0; i < length; i++) out[i] = ALPHABET[random.nextInt(ALPHABET.length)];
        return new String(out);
    }
}
