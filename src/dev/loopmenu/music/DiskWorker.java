package dev.loopmenu.music;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs file work in order on one daemon thread, which ends when there has been nothing to do for a while. */
final class DiskWorker {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private final ThreadPoolExecutor executor;
    private final AtomicInteger pending = new AtomicInteger();
    private final String name;

    DiskWorker(String name) {
        this.name = name;
        executor = new ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        executor.allowCoreThreadTimeOut(true);
    }

    /** True while work is waiting or running. An {@code after} step does not count. */
    boolean busy() { return pending.get() > 0; }

    /** {@code after} (may be null) runs on the worker thread too, even if the work failed. */
    void submit(Runnable work, Runnable after) {
        pending.incrementAndGet();
        executor.execute(() -> {
            try {
                work.run();
            } catch (Throwable t) {
                LOG.warn("Work on {} failed", name, t);
            } finally {
                pending.decrementAndGet();
            }
            if (after == null) return;
            try {
                after.run();
            } catch (Throwable t) {
                LOG.warn("Callback on {} failed", name, t);
            }
        });
    }
}
