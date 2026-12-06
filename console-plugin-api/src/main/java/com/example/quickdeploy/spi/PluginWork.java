package com.example.quickdeploy.spi;

import java.util.concurrent.Executor;

/** Accounts for work that outlives a request or starts on a timer. */
public interface PluginWork {
    /** Counts the work from submission through completion, including time spent queued. */
    void execute(Executor executor, Runnable task);

    /** Runs the task only while this release is active. */
    void runScheduled(Runnable task);
}
