package dev.ruikoto.gtnhmonitor.auth;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;

import dev.ruikoto.gtnhmonitor.storage.MonitorDatabase;

public final class AuthDatabaseFixture implements AutoCloseable, DashboardAuth.Storage {

    private final MonitorDatabase database;
    private final Path legacy;
    public final DashboardAuth auth;

    public AuthDatabaseFixture(Path directory, Clock clock) throws Exception {
        database = MonitorDatabase.open(directory.resolve("monitor.db"), clock.millis());
        legacy = directory.resolve("auth.json");
        auth = new DashboardAuth(this, clock);
        initialize(auth);
    }

    public void initialize(DashboardAuth service) throws Exception {
        database.execute(sql -> {
            service.initialize(sql, legacy);
            return null;
        });
    }

    @Override
    public <T> T read(MonitorDatabase.SqlQuery<T> job) throws IOException {
        try {
            return database.read(job);
        } catch (RuntimeException | IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException(ex);
        }
    }

    @Override
    public synchronized <T> T write(MonitorDatabase.SqlQuery<T> job) throws IOException {
        try {
            return database.execute(job);
        } catch (RuntimeException | IOException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException(ex);
        }
    }

    @Override
    public void close() throws Exception {
        database.close();
    }
}
