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
    private Long cachedVersion;
    private VersionQuery versioning;

    private static final class VersionQuery {
        final IXposedService service;
        final long deadline;
        final CompletableFuture<Long> result = new CompletableFuture<>();
        volatile boolean callReturned;

        VersionQuery(IXposedService service, long deadline) {
            this.service = service;
            this.deadline = deadline;
        }
    }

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
            if (expired(deadline)) {
                return failed(timeoutFailure());
            }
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

    CompletableFuture<Long> version(IXposedService candidate, long deadline) {
        VersionQuery query;
        boolean start;
        synchronized (this) {
            if (expired(deadline)) {
                return failed(timeoutFailure());
            }
            if (!isCurrent(candidate)) {
                return failed(versionDisconnected());
            }
            if (cachedVersion != null) {
                return CompletableFuture.completedFuture(cachedVersion);
            }
            start = versioning == null;
            if (start) {
                versioning = new VersionQuery(candidate, deadline);
            }
            query = versioning;
            if (query.service != candidate) {
                return failed(new IllegalStateException("NPatch remote version query is still finishing"));
            }
        }
        if (start) {
            CompletableFuture<Long> request = new CompletableFuture<>();
            request.whenComplete((value, failure) -> finishVersion(query, value, failure));
            dispatch(() -> {
                try {
                    if (!isCurrent(candidate)) {
                        throw versionDisconnected();
                    }
                    return candidate.getFrameworkVersionCode();
                } finally {
                    query.callReturned = true;
                }
            }, request, deadline, () -> retireVersion(query));
        }
        return deadline - query.deadline < 0 ? beforeDeadline(query.result, deadline) : query.result;
    }

    private void finishVersion(VersionQuery query, Long value, Throwable failure) {
        synchronized (this) {
            if (expired(query.deadline)) {
                failure = timeoutFailure();
            } else if (failure == null && !isCurrent(query.service)) {
                failure = versionDisconnected();
            }
            if (failure == null) {
                cachedVersion = value;
            }
            if (query.callReturned) {
                retireVersion(query);
            }
        }
        if (failure == null) {
            query.result.complete(value);
        } else {
            query.result.completeExceptionally(failure);
        }
    }

    private synchronized void retireVersion(VersionQuery query) {
        if (versioning == query) {
            versioning = null;
        }
    }

    private static RemoteException versionDisconnected() {
        return new RemoteException("NPatch remote service disconnected during version check");
    }

    private void finishOpen(CompletableFuture<IXposedService> attempt,
                            IXposedService candidate, Throwable failure) {
        synchronized (this) {
            if (failure == null) {
                try {
                    IBinder binder = candidate.asBinder();
                    binder.linkToDeath(() -> invalidate(candidate), 0);
                    if (!binder.isBinderAlive()) {
                        throw new RemoteException("NPatch remote service died during connection");
                    }
                    cachedVersion = null;
                    service = candidate;
                } catch (RemoteException | RuntimeException exception) {
                    failure = exception;
                }
                // The Provider returned; a timed-out call still inside the Provider keeps its slot.
                retire(attempt);
            }
        }
        if (failure == null) {
            try {
                connected.accept(candidate);
            } finally {
                if (isCurrent(candidate)) {
                    attempt.complete(candidate);
                } else {
                    attempt.completeExceptionally(new RemoteException("NPatch remote service disconnected during connection"));
                }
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
        VersionQuery query;
        synchronized (this) {
            if (service == candidate) {
                service = null;
                cachedVersion = null;
            }
            query = versioning != null && versioning.service == candidate ? versioning : null;
        }
        try {
            disconnected.accept(candidate);
        } finally {
            if (query != null) {
                query.result.completeExceptionally(versionDisconnected());
            }
        }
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

    private static <T> CompletableFuture<T> failed(Throwable failure) {
        CompletableFuture<T> result = new CompletableFuture<>();
        result.completeExceptionally(failure);
        return result;
    }

    private static boolean expired(long deadline) {
        return System.nanoTime() - deadline >= 0;
    }

    private static IllegalStateException timeoutFailure() {
        return new IllegalStateException("NPatch remote service connection timed out", new TimeoutException());
    }

    private static <T> CompletableFuture<T> beforeDeadline(CompletableFuture<T> source, long deadline) {
        CompletableFuture<T> result = new CompletableFuture<>();
        ScheduledFuture<?> timeout;
        try {
            timeout = TIMER.schedule(() -> result.completeExceptionally(timeoutFailure()),
                    Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException failure) {
            return failed(new IllegalStateException("NPatch remote deadline scheduler is unavailable", failure));
        }
        result.whenComplete((value, failure) -> timeout.cancel(false));
        source.whenComplete((value, failure) -> {
            if (expired(deadline)) {
                result.completeExceptionally(timeoutFailure());
            } else if (failure == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    private static <T> void dispatch(Callable<T> action, CompletableFuture<T> result,
                                     long deadline, Runnable finished) {
        Runnable task = () -> {
            try {
                if (result.isDone()) {
                    return;
                }
                if (expired(deadline)) {
                    throw timeoutFailure();
                }
                T value = action.call();
                if (expired(deadline)) {
                    throw timeoutFailure();
                }
                result.complete(value);
            } catch (Exception failure) {
                result.completeExceptionally(expired(deadline) ? timeoutFailure() : failure);
            } finally {
                finished.run();
            }
        };
        ScheduledFuture<?> timeout;
        try {
            timeout = TIMER.schedule(() -> {
                if (WORKERS.remove(task)) {
                    finished.run();
                }
                result.completeExceptionally(timeoutFailure());
            }, Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException failure) {
            finished.run();
            result.completeExceptionally(new IllegalStateException("NPatch remote deadline scheduler is unavailable", failure));
            return;
        }
        result.whenComplete((value, failure) -> timeout.cancel(false));
        try {
            WORKERS.execute(task);
            if (result.isDone() && WORKERS.remove(task)) {
                finished.run();
            }
        } catch (RejectedExecutionException failure) {
            finished.run();
            result.completeExceptionally(expired(deadline) ? timeoutFailure()
                    : new IllegalStateException("NPatch remote connection queue is full", failure));
        }
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
