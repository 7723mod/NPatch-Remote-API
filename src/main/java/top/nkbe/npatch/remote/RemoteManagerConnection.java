package top.nkbe.npatch.remote;

import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import io.github.libxposed.service.IXposedService;

final class RemoteManagerConnection {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            task -> daemon(task, "NPatch-RemoteConnect"));
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(
            1, task -> daemon(task, "NPatch-RemoteDeadline"));

    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private final Context context;
    private final String modulePackageName;
    private final Uri uri;
    private final Binder clientToken = new Binder();
    private final Consumer<IXposedService> connected;
    private final Consumer<IXposedService> disconnected;
    private volatile IXposedService service;
    private CompletableFuture<IXposedService> opening;

    RemoteManagerConnection(Context context, String modulePackageName, String authority,
                            Consumer<IXposedService> connected, Consumer<IXposedService> disconnected) {
        this.context = context;
        this.modulePackageName = modulePackageName;
        this.uri = Uri.parse("content://" + authority);
        this.connected = connected;
        this.disconnected = disconnected;
    }

    IXposedService current() {
        IXposedService candidate = service;
        return candidate != null && candidate.asBinder().isBinderAlive() ? candidate : null;
    }

    boolean isCurrent(IXposedService candidate) {
        return candidate != null && current() == candidate;
    }

    CompletableFuture<IXposedService> open(long deadline) {
        CompletableFuture<IXposedService> attempt;
        synchronized (this) {
            IXposedService candidate = current();
            if (candidate != null) {
                return CompletableFuture.completedFuture(candidate);
            }
            if (opening != null) {
                return opening;
            }
            attempt = new CompletableFuture<>();
            opening = attempt;
        }
        CompletableFuture<IXposedService> request = new CompletableFuture<>();
        request.whenComplete((candidate, failure) -> finishOpen(attempt, candidate, failure));
        dispatch(this::request, request, deadline, () -> retire(attempt));
        return attempt;
    }

    private void finishOpen(CompletableFuture<IXposedService> attempt,
                            IXposedService candidate, Throwable failure) {
        synchronized (this) {
            if (failure == null) {
                IBinder binder = candidate.asBinder();
                try {
                    binder.linkToDeath(() -> invalidate(candidate), 0);
                    if (!binder.isBinderAlive()) {
                        throw new RemoteException("NPatch remote service died during connection");
                    }
                    service = candidate;
                } catch (RemoteException exception) {
                    failure = exception;
                }
            }
        }
        if (failure == null) {
            try {
                connected.accept(candidate);
            } finally {
                attempt.complete(candidate);
            }
        } else {
            attempt.completeExceptionally(failure);
        }
    }

    private synchronized void retire(CompletableFuture<IXposedService> attempt) {
        if (opening == attempt) {
            opening = null;
        }
    }

    private void invalidate(IXposedService candidate) {
        synchronized (this) {
            if (service != candidate) {
                return;
            }
            service = null;
        }
        disconnected.accept(candidate);
    }

    private IXposedService request() {
        Bundle extras = new Bundle();
        extras.putString("modulePackageName", modulePackageName);
        extras.putBinder("clientToken", clientToken);
        Bundle result;
        try {
            result = context.getContentResolver().call(uri, "getRemoteService", null, extras);
        } catch (SecurityException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("NPatch remote service is unavailable", failure);
        }
        IBinder binder = result == null ? null : result.getBinder("binder");
        if (binder == null) {
            throw new SecurityException("NPatch rejected the remote service request for " + modulePackageName);
        }
        return IXposedService.Stub.asInterface(binder);
    }

    static long deadline() {
        return System.nanoTime() + TIMEOUT_NANOS;
    }

    static <T> T await(CompletableFuture<T> task, long deadline) {
        try {
            return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("NPatch remote service connection interrupted", exception);
        } catch (TimeoutException exception) {
            throw new IllegalStateException("NPatch remote service connection timed out", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("NPatch remote service is unavailable", cause);
        }
    }

    static <T> CompletableFuture<T> submit(Callable<T> action, long deadline) {
        CompletableFuture<T> result = new CompletableFuture<>();
        dispatch(action, result, deadline, () -> {});
        return result;
    }

    private static <T> void dispatch(Callable<T> action, CompletableFuture<T> result,
                                     long deadline, Runnable finished) {
        Runnable task = () -> {
            try {
                if (!result.isDone() && System.nanoTime() - deadline < 0) {
                    T value = action.call();
                    if (System.nanoTime() - deadline < 0) {
                        result.complete(value);
                    }
                }
            } catch (Exception failure) {
                result.completeExceptionally(failure);
            } finally {
                finished.run();
            }
        };
        ScheduledFuture<?> timeout = TIMER.schedule(() -> {
            if (result.completeExceptionally(new IllegalStateException(
                    "NPatch remote service connection timed out", new TimeoutException()))
                    && WORKERS.remove(task)) {
                finished.run();
            }
        }, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        result.whenComplete((value, failure) -> timeout.cancel(false));
        try {
            WORKERS.execute(task);
            if (result.isDone() && WORKERS.remove(task)) {
                finished.run();
            }
        } catch (RejectedExecutionException failure) {
            result.completeExceptionally(new IllegalStateException("NPatch remote connection queue is full", failure));
            finished.run();
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
