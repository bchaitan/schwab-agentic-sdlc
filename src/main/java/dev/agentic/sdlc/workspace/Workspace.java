package dev.agentic.sdlc.workspace;

import dev.agentic.sdlc.model.Artifacts.ChangeSet;
import dev.agentic.sdlc.model.Artifacts.FileChange;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Git-backed target codebase. Every mutating stage runs between a checkpoint
 * commit and either a new commit or {@code git reset --hard <checkpoint>}, which
 * gives exact rollback and a reviewable diff per stage. All writes go through a
 * path sandbox: nothing outside the workspace, nothing inside {@code .git}.
 */
public final class Workspace {

    private final Path root;

    /** @param root directory of the run's git repository (created by {@link #initialize}) */
    public Workspace(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** @return the workspace directory */
    public Path root() {
        return root;
    }

    /** Creates the workspace, optionally copying a seed codebase, and makes the baseline commit. */
    public String initialize(Path seed) {
        try {
            Files.createDirectories(root);
            if (seed != null && Files.isDirectory(seed)) copyTree(seed, root);
            git("init", "-q", "-b", "main");
            // build output and local data never enter checkpoints (kept out of the repo's own files on purpose)
            Files.writeString(root.resolve(".git/info/exclude"), "target/\ndata/\n*.log\n.DS_Store\n");
            git("add", "-A");
            git("commit", "-q", "--allow-empty", "-m", "baseline: workspace seeded");
            return head();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** @return the current commit id */
    public String head() {
        return git("rev-parse", "HEAD").trim();
    }

    /** Commits all changes (empty commit if none) and returns the new checkpoint id. */
    public synchronized String checkpoint(String message) {
        git("add", "-A");
        git("commit", "-q", "--allow-empty", "-m", message);
        return head();
    }

    /**
     * Hard-resets to a checkpoint and removes untracked files (keeping {@code target/}).
     *
     * @param commit checkpoint commit id
     */
    public synchronized void rollbackTo(String commit) {
        git("reset", "-q", "--hard", commit);
        git("clean", "-q", "-fd", "-e", "target/");
    }

    /**
     * @param name    tag name, e.g. {@code release/<run-id>}
     * @param message annotation message
     */
    public synchronized void tag(String name, String message) {
        git("tag", "-a", name, "-m", message);
    }

    /**
     * @param from start commit
     * @param to   end commit
     * @return {@code git diff --stat} output
     */
    public String diffStat(String from, String to) {
        return git("diff", "--stat", from, to).trim();
    }

    /** path -> lines added+removed. */
    public Map<String, Integer> numstat(String from, String to) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String line : git("diff", "--numstat", from, to).split("\n")) {
            String[] p = line.trim().split("\t");
            if (p.length < 3) continue;
            int a = p[0].equals("-") ? 0 : Integer.parseInt(p[0]);
            int d = p[1].equals("-") ? 0 : Integer.parseInt(p[1]);
            out.put(p[2], a + d);
        }
        return out;
    }

    /**
     * Writes a change set to disk (not committed; the orchestrator checkpoints or rolls back the stage).
     *
     * @param changes         files to create, modify or delete
     * @param allowedPrefixes write scope (exact paths or directory prefixes), or {@code null} for no restriction
     * @throws SecurityException if a path escapes the workspace or is outside the write scope
     */
    public synchronized void apply(ChangeSet changes, Set<String> allowedPrefixes) {
        for (FileChange fc : changes.files()) {
            Path target = resolveSafe(fc.path());
            String rel = root.relativize(target).toString().replace('\\', '/');
            if (allowedPrefixes != null && allowedPrefixes.stream().noneMatch(rel::startsWith)) {
                throw new SecurityException("change to '" + rel + "' is outside this stage's write scope " + allowedPrefixes);
            }
            try {
                switch (fc.action().toUpperCase(Locale.ROOT)) {
                    case "DELETE" -> Files.deleteIfExists(target);
                    case "CREATE", "MODIFY" -> {
                        Files.createDirectories(target.getParent());
                        Files.writeString(target, fc.content() == null ? "" : fc.content(), StandardCharsets.UTF_8);
                    }
                    default -> throw new IllegalArgumentException("unknown action " + fc.action() + " for " + fc.path());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** Path sandbox: rejects absolute paths, traversal, and .git. */
    public Path resolveSafe(String relative) {
        if (relative == null || relative.isBlank()) throw new SecurityException("empty path");
        Path p = Paths.get(relative);
        if (p.isAbsolute()) throw new SecurityException("absolute path rejected: " + relative);
        Path resolved = root.resolve(p).normalize();
        if (!resolved.startsWith(root)) throw new SecurityException("path escapes workspace: " + relative);
        Path rel = root.relativize(resolved);
        if (rel.getNameCount() > 0 && rel.getName(0).toString().equals(".git")) {
            throw new SecurityException("writes to .git are forbidden: " + relative);
        }
        return resolved;
    }

    /** @return true if the workspace has no source files (greenfield) */
    public boolean isEmpty() {
        return listFiles().isEmpty();
    }

    /** Tracked-or-untracked source files, excluding build output and VCS metadata. */
    public List<String> listFiles() {
        if (!Files.isDirectory(root)) return List.of();
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !p.startsWith(".git/") && !p.startsWith("target/") && !p.contains("/target/"))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * @param relative workspace-relative path
     * @return the file's text
     */
    public String read(String relative) {
        try {
            return Files.readString(resolveSafe(relative));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * @param relative workspace-relative path
     * @return true if the file exists
     */
    public boolean exists(String relative) {
        return Files.exists(resolveSafe(relative));
    }

    /**
     * Runs git in the workspace as the {@code sdlc-agent} identity with signing disabled and a 60 second timeout.
     *
     * @param args git arguments
     * @return combined output
     * @throws IllegalStateException if git fails or times out
     */
    private String git(String... args) {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=sdlc-agent", "-c", "user.email=sdlc-agent@localhost",
                "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false"));
        cmd.addAll(Arrays.asList(args));
        try {
            Process p = new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("git timed out: " + cmd);
            }
            if (p.exitValue() != 0) throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + out);
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("git not available", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * @param src directory to copy
     * @param dst destination directory
     * @throws IOException on a copy failure
     */
    public static void copyTree(Path src, Path dst) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (!dir.equals(src) && (name.equals(".git") || name.equals("target"))) return FileVisitResult.SKIP_SUBTREE;
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, dst.resolve(src.relativize(file).toString()), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
