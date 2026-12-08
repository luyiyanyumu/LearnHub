package org.dyh.learnhub.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Only artifacts owned by document scanning are staged; the uploaded file and reader data live separately. */
final class DocumentScanReset {
    private static final Set<String> SCAN_NAMES = Set.of("ingestion.json", "pending-scan.json", "pending-scan-progress.json",
            "paused-extraction.json", "assets", "local-scan", "vision", "formula-ocr", "formula-crops", "block-recognition");
    private static final Pattern SCAN_FILE = Pattern.compile("(?:ingestion-|history-)[a-f0-9]{64}\\.json|document-[a-f0-9]{64}\\.md|layout-.+\\.json|p[0-9]+-.+\\.png");

    private final Path directory;
    private final List<Path> entries;
    private final String stamp;
    private Path staged;

    private DocumentScanReset(Path directory, List<Path> entries, String stamp) {
        this.directory = directory;
        this.entries = entries;
        this.stamp = stamp;
    }

    static DocumentScanReset inspect(Path uploads, long id) throws IOException {
        if (id <= 0) throw new IllegalArgumentException("资料 ID 无效");
        Path derived = uploads.toAbsolutePath().normalize().resolve(".derived");
        Path directory = derived.resolve(Long.toString(id));
        if (Files.isSymbolicLink(derived) || Files.isSymbolicLink(directory)) throw new IOException("扫描结果目录无效");
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return new DocumentScanReset(directory, List.of(), "");
        List<Path> entries;
        try (var children = Files.list(directory)) {
            entries = children.filter(path -> {
                String name = path.getFileName().toString();
                return SCAN_NAMES.contains(name) || SCAN_FILE.matcher(name).matches();
            }).sorted().toList();
        }
        var stamp = new StringBuilder();
        for (Path entry : entries) {
            var attrs = Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            stamp.append(entry.getFileName()).append(':').append(attrs.size()).append(':')
                    .append(attrs.lastModifiedTime()).append(':').append(attrs.fileKey()).append('\n');
        }
        return new DocumentScanReset(directory, entries, stamp.toString());
    }

    String stamp() { return stamp; }

    void stage() throws IOException {
        if (entries.isEmpty()) return;
        staged = Files.createTempDirectory(directory.getParent(), ".scan-reset-" + directory.getFileName() + "-");
        for (Path entry : entries) Files.move(entry, staged.resolve(entry.getFileName()));
    }

    void restore() throws IOException {
        if (staged == null) return;
        try (var children = Files.list(staged)) {
            for (Path entry : children.toList()) Files.move(entry, directory.resolve(entry.getFileName()));
        }
        Files.delete(staged);
        staged = null;
    }

    void discard() throws IOException {
        if (staged == null) return;
        // Files.walk does not follow symbolic links. The staging directory is unique to this reset.
        try (var tree = Files.walk(staged)) {
            for (Path entry : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
        }
        staged = null;
    }
}
