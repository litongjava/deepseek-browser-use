package nexus.io.ai.browser.service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Ends a page call that Playwright itself would wait for without limit, such as page.title() after its reply was lost.
 * Otherwise one such call holds the task until the whole script times out.
 */
final class StepLimit {
  private static final ScheduledExecutorService CLOCK = Executors.newSingleThreadScheduledExecutor(task -> {
    Thread thread = new Thread(task, "dsb-step-limit");
    thread.setDaemon(true);
    return thread;
  });

  private final Thread caller = Thread.currentThread();
  private boolean finished;
  private boolean expired;

  private StepLimit() {
  }

  static <T> T run(long limitMs, String method, Supplier<T> call) {
    if (limitMs <= 0) {
      return call.get();
    }
    StepLimit limit = new StepLimit();
    ScheduledFuture<?> alarm = CLOCK.scheduleAtFixedRate(limit::expire, limitMs, 1000, TimeUnit.MILLISECONDS);
    try {
      T value = call.get();
      limit.finish();
      return value;
    } catch (RuntimeException error) {
      if (limit.finish()) {
        throw new IllegalStateException(method + " got no reply within " + limitMs / 1000.0 + " s and was stopped;"
            + " its effect is unknown. Read the page state first. If this repeats, close the task and start it again", error);
      }
      throw error;
    } finally {
      alarm.cancel(false);
    }
  }

  /** Repeats, because an event handler running inside the call can consume the interrupt. */
  private synchronized void expire() {
    if (!finished) {
      expired = true;
      caller.interrupt();
    }
  }

  /** True when the limit ended the call. The interrupt was meant for that call only. */
  private synchronized boolean finish() {
    finished = true;
    if (expired) {
      Thread.interrupted();
    }
    return expired;
  }
}
