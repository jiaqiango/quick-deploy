package com.example.quickdeploy.console;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.ConsoleHandover;
import com.example.quickdeploy.spi.PluginWork;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
class PluginManager {
    private static final Logger log = LoggerFactory.getLogger(PluginManager.class);
    private final PluginStore store;
    private final ConfigurableEnvironment environment;
    private final ServletContext servletContext;
    private final ConsoleHandover handover;
    private final Map<PluginDefinition, Slot> slots = new EnumMap<>(PluginDefinition.class);
    private final ExecutorService operations = Executors.newCachedThreadPool(task -> thread(task, "console-plugin-operation"));
    private volatile boolean closed;

    PluginManager(PluginStore store, ConfigurableEnvironment environment,
                  ServletContext servletContext, ConsoleHandover handover) {
        this.store = store;
        this.environment = environment;
        this.servletContext = servletContext;
        this.handover = handover;
        for (PluginDefinition definition : PluginDefinition.values()) {
            slots.put(definition, new Slot(definition));
        }
    }

    enum Phase { INACTIVE, LOADING, WAITING_FOR_IDLE, ACTIVE, FAILED }

    record Status(String id, String label, String entryPage, String activeVersion, String pendingVersion,
                  Phase phase, String message, List<String> versions) {
    }

    List<Status> list() {
        return slots.values().stream().map(this::status).toList();
    }

    PluginStore.Installed upload(PluginDefinition definition, InputStream bundle) throws IOException {
        return store.install(definition, bundle);
    }

    Status activate(PluginDefinition definition, String version) throws IOException {
        Slot slot = slots.get(definition);
        PluginStore.Installed installed = store.load(definition, version);
        synchronized (slot) {
            if (closed || slot.busy) {
                throw new BusinessException(409, "A plugin operation is already running or the console is stopping");
            }
            if (slot.active == null || !slot.active.installed.version().equals(version)) {
                submit(slot, version, () -> loadAndActivate(slot, installed, true));
            } else {
                slot.phase = Phase.ACTIVE;
                slot.message = null;
            }
        }
        return status(slot);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void restore() {
        for (Slot slot : slots.values()) {
            synchronized (slot) {
                if (!closed && !slot.busy && slot.active == null) {
                    submit(slot, null, () -> restore(slot));
                }
            }
        }
    }

    private void restore(Slot slot) throws Exception {
        String version = store.activeVersion(slot.definition);
        if (version != null) {
            setPending(slot, version);
            loadAndActivate(slot, store.load(slot.definition, version), false);
            return;
        }
        var seed = store.seed(slot.definition);
        if (Files.notExists(seed)) {
            synchronized (slot) {
                slot.phase = Phase.INACTIVE;
            }
            return;
        }
        PluginStore.Installed installed;
        try (InputStream bundle = Files.newInputStream(seed)) {
            installed = store.install(slot.definition, bundle);
        }
        setPending(slot, installed.version());
        loadAndActivate(slot, installed, true);
    }

    private void setPending(Slot slot, String version) {
        synchronized (slot) {
            slot.pending = version;
        }
    }

    private void submit(Slot slot, String version, Operation operation) {
        slot.busy = true;
        slot.phase = Phase.LOADING;
        slot.pending = version;
        slot.message = null;
        try {
            operations.execute(() -> {
                try {
                    operation.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failure(slot, e);
                } catch (Exception | LinkageError | ServiceConfigurationError e) {
                    failure(slot, e);
                } finally {
                    synchronized (slot) {
                        slot.pending = null;
                        slot.busy = false;
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            slot.busy = false;
            slot.pending = null;
            throw new BusinessException(503, "Console is stopping", e);
        }
    }

    private void failure(Slot slot, Throwable error) {
        synchronized (slot) {
            slot.phase = Phase.FAILED;
            slot.message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        }
        log.warn("Plugin operation failed for {}", slot.definition.id, error);
    }

    private void loadAndActivate(Slot slot, PluginStore.Installed installed, boolean persist) throws Exception {
        Version candidate = new Version(slot, installed);
        candidate.runtime = PluginRuntime.open(slot.definition, installed, environment, servletContext, candidate);
        Version old = null;
        boolean committed = false;
        try {
            synchronized (slot) {
                while (!closed && slot.active != null && slot.active.inUse != 0) {
                    slot.phase = Phase.WAITING_FOR_IDLE;
                    slot.wait();
                }
                if (closed) {
                    throw new InterruptedException("Console is stopping");
                }
                if (persist) {
                    store.setActiveVersion(slot.definition, installed.version());
                }
                old = slot.active;
                slot.active = candidate;
                slot.phase = Phase.ACTIVE;
                committed = true;
            }
        } finally {
            if (!committed) {
                candidate.runtime.close();
            }
            if (old != null) {
                old.runtime.close();
            }
        }
    }

    Request access(PluginDefinition definition) {
        Slot slot = slots.get(definition);
        synchronized (slot) {
            if (closed || slot.active == null) {
                return null;
            }
            return new Request(slot.active);
        }
    }

    PluginStore.Installed active(PluginDefinition definition) {
        Slot slot = slots.get(definition);
        synchronized (slot) {
            return slot.active == null ? null : slot.active.installed;
        }
    }

    private Status status(Slot slot) {
        List<String> versions = store.versions(slot.definition);
        synchronized (slot) {
            String current = slot.active == null ? null : slot.active.installed.version();
            return new Status(slot.definition.id, slot.definition.label, slot.definition.entryPage(), current,
                    slot.pending, slot.phase, slot.message, versions);
        }
    }

    @PreDestroy
    void close() {
        closed = true;
        operations.shutdownNow();
        for (Slot slot : slots.values()) {
            Version retire;
            synchronized (slot) {
                retire = slot.active;
                slot.active = null;
                if (retire != null && retire.inUse != 0) {
                    retire.closeWhenIdle = true;
                    retire = null;
                }
                slot.notifyAll();
            }
            if (retire != null) {
                retire.runtime.close();
            }
        }
    }

    private static Thread thread(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.setContextClassLoader(PluginManager.class.getClassLoader());
        return thread;
    }

    private interface Operation {
        void run() throws Exception;
    }

    private final class Slot {
        private final PluginDefinition definition;
        private Version active;
        private boolean busy;
        private Phase phase = Phase.INACTIVE;
        private String pending;
        private String message;

        private Slot(PluginDefinition definition) {
            this.definition = definition;
        }
    }

    private final class Version implements PluginWork {
        private final Slot slot;
        private final PluginStore.Installed installed;
        private PluginRuntime runtime;
        private int inUse;
        private boolean closeWhenIdle;

        private Version(Slot slot, PluginStore.Installed installed) {
            this.slot = slot;
            this.installed = installed;
        }

        @Override
        public void execute(Executor executor, Runnable task) {
            synchronized (slot) {
                if (closed || slot.active != this) {
                    throw new RejectedExecutionException("Plugin version is not active");
                }
                handover.beginBackgroundTask();
                inUse++;
            }
            AtomicBoolean finished = new AtomicBoolean();
            Runnable finish = () -> {
                if (finished.compareAndSet(false, true)) {
                    handover.finishBackgroundTask();
                    release();
                }
            };
            try {
                executor.execute(() -> {
                    try {
                        task.run();
                    } finally {
                        finish.run();
                    }
                });
            } catch (RuntimeException | Error error) {
                finish.run();
                throw error;
            }
        }

        @Override
        public void runScheduled(Runnable task) {
            synchronized (slot) {
                if (closed || slot.active != this || !handover.beginScheduled()) {
                    return;
                }
                inUse++;
            }
            try {
                task.run();
            } finally {
                handover.finishScheduled();
                release();
            }
        }

        private void release() {
            boolean dispose;
            synchronized (slot) {
                inUse--;
                dispose = inUse == 0 && closeWhenIdle;
                if (inUse == 0) {
                    slot.notifyAll();
                }
            }
            if (dispose) {
                // A build or Git scheduler thread may release the final lease.
                thread(runtime::close, "console-plugin-dispose").start();
            }
        }
    }

    final class Request implements AutoCloseable {
        private final Version version;

        private Request(Version version) {
            this.version = version;
            version.inUse++;
        }

        Servlet servlet() {
            return version.runtime.servlet();
        }

        @Override
        public void close() {
            version.release();
        }
    }
}
