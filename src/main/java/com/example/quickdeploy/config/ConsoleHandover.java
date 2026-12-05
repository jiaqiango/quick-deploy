package com.example.quickdeploy.config;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** New consoles remain passive until the independent daemon retires the previous writer. */
@Component
public class ConsoleHandover {
    private enum Role { WARMING, ACTIVE, RETIRING, ABORTED }
    private Role role;
    private int backgroundTasks;
    private boolean ready;
    private int requests;

    public ConsoleHandover(DeployProperties properties) {
        role = properties.getHandoverSecret().isBlank() ? Role.ACTIVE : Role.WARMING;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void ready() {
        ready = true;
    }

    @EventListener(ContextClosedEvent.class)
    public synchronized void onShutdown() {
        if (role == Role.WARMING) {
            role = Role.ABORTED;
            notifyAll();
        }
    }

    public synchronized boolean isReady() {
        return ready && role != Role.ABORTED;
    }

    public synchronized void awaitActivation() throws InterruptedException {
        while (role == Role.WARMING) wait();
    }

    public synchronized boolean enterApiRequest() throws InterruptedException {
        while (role == Role.WARMING) wait();
        if (role == Role.ABORTED) return false;
        requests++;
        return true;
    }

    public synchronized void beginRequest() {
        requests++;
    }

    public synchronized void endRequest() {
        requests--;
        notifyAll();
    }

    public synchronized boolean activate() {
        if (role == Role.ABORTED) return false;
        role = Role.ACTIVE;
        notifyAll();
        return true;
    }

    public synchronized void pause() {
        if (role == Role.WARMING) {
            role = Role.ABORTED;
        } else if (role == Role.ACTIVE) {
            role = Role.RETIRING;
        }
        notifyAll();
    }

    public synchronized boolean idle() {
        return role != Role.ACTIVE && backgroundTasks == 0 && requests == 0;
    }

    public synchronized boolean beginScheduled() {
        if (role != Role.ACTIVE) return false;
        backgroundTasks++;
        return true;
    }

    public synchronized void finishScheduled() {
        backgroundTasks--;
        notifyAll();
    }

    public synchronized void beginBackgroundTask() {
        backgroundTasks++;
    }

    public synchronized void finishBackgroundTask() {
        backgroundTasks--;
        notifyAll();
    }

    public Runnable track(Runnable work) {
        beginBackgroundTask();
        return () -> {
            try {
                work.run();
            } finally {
                finishBackgroundTask();
            }
        };
    }
}
