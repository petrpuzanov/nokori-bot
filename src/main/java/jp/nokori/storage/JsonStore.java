package jp.nokori.storage;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;
import jp.nokori.domain.Market;
import java.nio.file.*;
import java.io.IOException;

public final class JsonStore implements Market.Store {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    public JsonStore(Path file) { this.file = file.toAbsolutePath(); }

    @Override public Market.Snapshot load() {
        if (!Files.exists(file)) return Market.Snapshot.empty();
        try { return mapper.readValue(file.toFile(), Market.Snapshot.class); }
        catch (JacksonException e) { throw new IllegalStateException("Cannot read marketplace data; refusing to overwrite it.", e); }
    }

    @Override public void save(Market.Snapshot snapshot) {
        Path temp = null;
        try {
            Files.createDirectories(file.getParent());
            temp = Files.createTempFile(file.getParent(), "nokori-", ".tmp");
            mapper.writeValue(temp.toFile(), snapshot);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("Cannot persist marketplace transition.", e);
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
        }
    }
}
