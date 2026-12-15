package me.nolag.config;

import me.nolag.platform.SchedulerAdapter;
import me.nolag.platform.SchedulerAdapter.TaskHandle;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class ConfigIOStore {

    private final Object diskLock = new Object();
    private final Object writeMonitor = new Object();
    private final AtomicLong saveSequence = new AtomicLong();
    private final AtomicLong latestWrittenSaveSequence = new AtomicLong();
    private int inFlightConfigWrites;
    private long latestPendingSaveSequence;
    private String latestPendingSaveYaml;

    public long nextSaveSequence() {
        return saveSequence.incrementAndGet();
    }

    public void saveSync(File configFile, String yamlContent, long sequence, Logger logger) {
        recordPendingConfigWrite(yamlContent, sequence);
        writeConfigString(configFile, yamlContent, sequence, logger);
    }

    public void dispatchWrite(
            File configFile,
            String yamlContent,
            long sequence,
            SchedulerAdapter schedulerAdapter,
            boolean allowAsync,
            Logger logger) {
        recordPendingConfigWrite(yamlContent, sequence);
        if (!allowAsync || schedulerAdapter == null) {
            writeConfigString(configFile, yamlContent, sequence, logger);
            return;
        }
        synchronized (writeMonitor) {
            inFlightConfigWrites++;
        }
        TaskHandle task;
        boolean dispatched = false;
        try {
            task = schedulerAdapter.runAsync(() -> {
                try {
                    writeConfigString(configFile, yamlContent, sequence, logger);
                } finally {
                    finishInFlightConfigWrite();
                }
            });
            dispatched = task != null && !task.isCancelled();
        } catch (RuntimeException exception) {
            if (logger != null) {
                logger.log(Level.WARNING, "Async config save failed to schedule; falling back to synchronous write: "
                        + exception.getMessage(), exception);
            }
        } finally {
            if (!dispatched) {
                finishInFlightConfigWrite();
            }
        }
        if (!dispatched) {
            writeConfigString(configFile, yamlContent, sequence, logger);
        }
    }

    public void flushPendingWrites(File configFile, Logger logger) {
        long deadlineNanos = System.nanoTime() + 2_000_000_000L;
        synchronized (writeMonitor) {
            while (inFlightConfigWrites > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMillis = Math.max(1L, remainingNanos / 1_000_000L);
                try {
                    writeMonitor.wait(waitMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        writePendingIfUnwritten(configFile, logger);
    }

    public void writePendingIfUnwritten(File configFile, Logger logger) {
        final String pendingYaml;
        final long pendingSequence;
        synchronized (writeMonitor) {
            pendingYaml = latestPendingSaveYaml;
            pendingSequence = latestPendingSaveSequence;
        }
        if (pendingYaml != null && pendingSequence > latestWrittenSaveSequence.get()) {
            writeConfigString(configFile, pendingYaml, pendingSequence, logger);
        }
    }

    public String readOrCreateConfigString(
            File configFile,
            Supplier<InputStream> defaultResourceSupplier,
            Logger logger) throws IOException {
        Path path = configFile.toPath();
        if (Files.exists(path)) {
            return readStringWithCharsetFallback(path, logger);
        }
        synchronized (diskLock) {
            if (Files.exists(path)) {
                return readStringWithCharsetFallback(path, logger);
            }
            if (defaultResourceSupplier == null) {
                return "";
            }
            try (InputStream defaults = defaultResourceSupplier.get()) {
                if (defaults == null) {
                    if (logger != null) {
                        logger.warning("Embedded config.yml resource is missing; skipping empty file creation.");
                    }
                    return "";
                }
                String defaultYaml = new String(defaults.readAllBytes(), StandardCharsets.UTF_8);
                writeConfigAtomically(path, defaultYaml);
                return defaultYaml;
            }
        }
    }

    public YamlConfiguration parseConfigSnapshotFromDisk(
            File configFile,
            Supplier<InputStream> defaultResourceSupplier,
            String context,
            Logger logger) {
        try {
            String rawYaml = readOrCreateConfigString(configFile, defaultResourceSupplier, logger);
            YamlConfiguration candidate = new YamlConfiguration();
            candidate.loadFromString(rawYaml);
            return candidate;
        } catch (IOException | InvalidConfigurationException | RuntimeException exception) {
            if (logger != null) {
                logger.warning("Failed to load config.yml cleanly during " + context + ": " + exception.getMessage());
            }
            return null;
        }
    }

    public YamlConfiguration loadEmbeddedDefaults(Supplier<InputStream> defaultResourceSupplier, Logger logger) {
        if (defaultResourceSupplier == null) {
            return null;
        }
        try (InputStream defaultsStream = defaultResourceSupplier.get()) {
            if (defaultsStream == null) {
                return null;
            }
            try (InputStreamReader reader = new InputStreamReader(defaultsStream, StandardCharsets.UTF_8)) {
                return YamlConfiguration.loadConfiguration(reader);
            }
        } catch (IOException | RuntimeException exception) {
            if (logger != null) {
                logger.warning("Failed to read embedded config.yml defaults: " + exception.getMessage());
            }
            return null;
        }
    }

    public void backupConfigBeforeMigration(File dataFolder, String migrationTag, Logger logger) {
        File configFile = new File(dataFolder, "config.yml");
        if (!configFile.exists()) {
            return;
        }
        File backupFile = new File(dataFolder, "config.yml." + migrationTag + ".bak");
        if (backupFile.exists()) {
            return;
        }
        synchronized (diskLock) {
            if (backupFile.exists() || !configFile.exists()) {
                return;
            }
            try {
                Files.copy(configFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                if (logger != null) {
                    logger.info("Backed up existing config.yml to " + backupFile.getName() + " before migrating.");
                }
            } catch (IOException exception) {
                if (logger != null) {
                    logger.warning("Could not back up config.yml before migration: " + exception.getMessage());
                }
            }
        }
    }

    public static String readStringWithCharsetFallback(Path path, Logger logger) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException malformed) {
            if (logger != null) {
                logger.warning("config.yml contains non-UTF-8 bytes (" + malformed.getMessage()
                        + "); decoding with replacement characters. Save config.yml as UTF-8.");
            }
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        }
    }

    public static YamlConfiguration cloneWithDefaults(FileConfiguration source) {
        YamlConfiguration copy = new YamlConfiguration();
        if (source != null) {
            try {
                copy.loadFromString(source.saveToString());
            } catch (InvalidConfigurationException ignored) {
                for (String path : source.getKeys(true)) {
                    if (!source.isConfigurationSection(path)) {
                        copy.set(path, source.get(path));
                    }
                }
            }
            if (source.getDefaults() != null) {
                copy.setDefaults(source.getDefaults());
            }
        }
        return copy;
    }

    public static void writeConfigAtomically(Path target, String yamlContent) throws IOException {
        Path parent = target.getParent();
        Path temporary = null;
        try {
            if (parent != null) {
                Files.createDirectories(parent);
                temporary = Files.createTempFile(parent, "config.yml-", ".tmp");
            } else {
                temporary = Files.createTempFile("nolag-config-", ".tmp");
            }
            Files.writeString(temporary, yamlContent, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void recordPendingConfigWrite(String yamlContent, long sequence) {
        synchronized (writeMonitor) {
            if (sequence >= latestPendingSaveSequence) {
                latestPendingSaveSequence = sequence;
                latestPendingSaveYaml = yamlContent;
            }
        }
    }

    private void finishInFlightConfigWrite() {
        synchronized (writeMonitor) {
            if (inFlightConfigWrites > 0) {
                inFlightConfigWrites--;
            }
            if (inFlightConfigWrites == 0) {
                writeMonitor.notifyAll();
            }
        }
    }

    private void writeConfigString(File configFile, String yamlContent, long sequence, Logger logger) {
        if (sequence < latestWrittenSaveSequence.get()) {
            return;
        }
        Path target = configFile.toPath();
        Path parent = target.getParent();
        Path temporary = null;
        try {
            if (parent != null) {
                Files.createDirectories(parent);
                temporary = Files.createTempFile(parent, "config.yml-", ".tmp");
            } else {
                temporary = Files.createTempFile("nolag-config-", ".tmp");
            }
            Files.writeString(temporary, yamlContent, StandardCharsets.UTF_8);
            synchronized (diskLock) {
                if (sequence < latestWrittenSaveSequence.get()) {
                    return;
                }
                try {
                    Files.move(temporary, target,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
                latestWrittenSaveSequence.accumulateAndGet(sequence, Math::max);
            }
        } catch (IOException | RuntimeException exception) {
            if (logger != null) {
                logger.log(Level.WARNING, "Failed to save config.yml", exception);
            }
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                }
            }
        }
    }
}
