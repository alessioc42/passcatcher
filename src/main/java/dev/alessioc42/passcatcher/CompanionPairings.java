package dev.alessioc42.passcatcher;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Paired browsers in one encrypted file. Written only when a browser is added or removed. An
 * unreadable file is reported and never replaced silently, because Keystore errors can be temporary.
 */
final class CompanionPairings {
    static final int MAX_PAIRINGS = 8;
    private static final String FILE_NAME = "companion-pairings.bin";

    static final class Pairing {
        final String id;
        final String name;
        final byte[] key;
        final long createdAt;

        Pairing(String id, String name, byte[] key, long createdAt) {
            this.id = id;
            this.name = name;
            this.key = key;
            this.createdAt = createdAt;
        }
    }

    private final File file;
    private final StoreCipher cipher;
    private volatile List<Pairing> loaded; // null until a load succeeded

    CompanionPairings(File directory, StoreCipher cipher) {
        this.file = new File(directory, FILE_NAME);
        this.cipher = cipher;
    }

    /** Loads if necessary. Throws if the file exists but cannot be read. Never call on the main thread. */
    synchronized List<Pairing> load() throws IOException {
        if (loaded != null) return loaded;
        if (!file.exists()) return loaded = Collections.emptyList();
        List<Pairing> out = new ArrayList<>();
        try {
            Map<String, Object> root = MiniJson.parseObject(
                    new String(cipher.decrypt(Files.readAllBytes(file.toPath())), StandardCharsets.UTF_8));
            for (Object item : MiniJson.getArray(root, "pairings")) {
                Map<String, Object> entry = MiniJson.asObject(item);
                byte[] key = Base64.getDecoder().decode(MiniJson.getString(entry, "key"));
                if (key.length != 32) throw new IOException("Bad pairing key");
                out.add(new Pairing(MiniJson.getString(entry, "id"), MiniJson.getString(entry, "name"),
                        key, MiniJson.asLong(entry.get("createdAt"))));
            }
        } catch (RuntimeException ex) {
            throw new IOException("Pairings file is damaged", ex);
        }
        return loaded = Collections.unmodifiableList(out);
    }

    /** What is currently known. Never waits for the disk or the Keystore. */
    List<Pairing> snapshot() {
        List<Pairing> now = loaded;
        return now == null ? Collections.emptyList() : now;
    }

    /** Returns false if the limit is reached. */
    synchronized boolean add(String name, byte[] key, long nowMillis) throws IOException {
        List<Pairing> next = new ArrayList<>(load());
        if (next.size() >= MAX_PAIRINGS) return false;
        next.add(new Pairing(UUID.randomUUID().toString(), name, key, nowMillis));
        save(next);
        return true;
    }

    synchronized void remove(String id) throws IOException {
        List<Pairing> next = new ArrayList<>(load());
        if (next.removeIf(p -> p.id.equals(id))) save(next);
    }

    /** Explicit user decision after a failed load. */
    synchronized void reset() throws IOException {
        Files.deleteIfExists(file.toPath());
        loaded = Collections.emptyList();
    }

    private void save(List<Pairing> next) throws IOException {
        List<Object> items = new ArrayList<>();
        for (Pairing p : next) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", p.id);
            entry.put("name", p.name);
            entry.put("suite", 1);
            entry.put("key", Base64.getEncoder().encodeToString(p.key));
            entry.put("createdAt", p.createdAt);
            items.add(entry);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("v", 1);
        root.put("pairings", items);
        byte[] sealed = cipher.encrypt(MiniJson.stringify(root).getBytes(StandardCharsets.UTF_8));

        File directory = file.getParentFile();
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Cannot create directory");
        File temp = new File(directory, FILE_NAME + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(sealed);
                out.getFD().sync();
            }
            if (!temp.renameTo(file)) throw new IOException("Atomic rename failed");
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
        loaded = Collections.unmodifiableList(next);
    }
}
