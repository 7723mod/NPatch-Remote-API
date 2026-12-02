package top.nkbe.npatch.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.FileNotFoundException;
import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;

import io.github.libxposed.service.IXposedService;

/**
 * Public NPatch client for module applications that cannot receive the normal libxposed provider
 * callback in local patching mode.
 *
 * <p>Writes use the standard {@link IXposedService} contract. Injected target access is a
 * framework-internal, read-only path and is intentionally not exposed by this module-app SDK.</p>
 */
public final class NPatchRemoteClient {
    public static final String DEFAULT_AUTHORITY = "top.nkbe.npatch.remote";

    /** @deprecated Use {@link #DEFAULT_AUTHORITY}. */
    @Deprecated
    public static final String AUTHORITY = DEFAULT_AUTHORITY;

    /**
     * Minimum NPatch Manager version code required by this SDK version.
     * Corresponds to NPatch v1.0.7 which introduced the Remote API provider.
     */
    public static final long MIN_MANAGER_VERSION = 10700;
    private static final Map<String, NPatchRemoteClient> CLIENT_CACHE = new ConcurrentHashMap<>();

    private final Context context;
    private final String modulePackageName;
    private final String authority;
    private final RemoteManagerConnection connection;
    private final Map<String, RemotePreferences> preferences = new ConcurrentHashMap<>();

    private NPatchRemoteClient(
            Context context,
            String modulePackageName,
            String authority
    ) {
        this.context = context;
        this.modulePackageName = modulePackageName;
        this.authority = authority;
        this.connection = new RemoteManagerConnection(context, modulePackageName, authority,
                service -> preferences.values().forEach(group -> group.load(service)),
                service -> preferences.values().forEach(group -> group.disconnect(service)));
    }

    public static NPatchRemoteClient connect(Context context) {
        return connect(context, context.getPackageName());
    }

    public static NPatchRemoteClient connect(Context context, String modulePackageName) {
        return connect(context, modulePackageName, DEFAULT_AUTHORITY);
    }

    public static NPatchRemoteClient connect(
            Context context,
            String modulePackageName,
            String authority
    ) {
        NPatchRemoteClient client = clientFor(context, modulePackageName, authority);
        client.getService();
        return client;
    }

    private static NPatchRemoteClient clientFor(Context context, String modulePackageName, String authority) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(modulePackageName, "modulePackageName");
        Objects.requireNonNull(authority, "authority");
        if (authority.codePoints().allMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("authority is empty");
        }
        Context application = context.getApplicationContext();
        String key = context.getApplicationInfo().uid + ":" + authority + ":" + modulePackageName;
        return CLIENT_CACHE.computeIfAbsent(key, ignored ->
                new NPatchRemoteClient(application == null ? context : application, modulePackageName, authority));
    }

    public static CompletableFuture<NPatchRemoteClient> connectAsync(Context context) {
        return connectAsync(context, context.getPackageName());
    }

    public static CompletableFuture<NPatchRemoteClient> connectAsync(
            Context context,
            String modulePackageName
    ) {
        return connectAsync(context, modulePackageName, DEFAULT_AUTHORITY);
    }

    public static CompletableFuture<NPatchRemoteClient> connectAsync(
            Context context,
            String modulePackageName,
            String authority
    ) {
        try {
            NPatchRemoteClient client = clientFor(context, modulePackageName, authority);
            return expose(client.connection.open(RemoteManagerConnection.deadline()).thenApply(service -> client));
        } catch (RuntimeException failure) {
            return failedConnection(failure);
        }
    }

    /**
     * Connects to the NPatch Manager and verifies protocol compatibility.
     *
     * <p>After establishing the connection, this method calls
     * {@code getFrameworkVersionCode()} on the remote service and throws
     * {@link IncompatibleManagerException} if the Manager is older than
     * {@link #MIN_MANAGER_VERSION}.</p>
     *
     * @throws IncompatibleManagerException if the Manager version is too old
     * @throws IllegalStateException if the connection fails
     * @throws SecurityException if the module is rejected
     */
    public static NPatchRemoteClient connectChecked(Context context) {
        return connectChecked(context, context.getPackageName(), DEFAULT_AUTHORITY);
    }

    /** @see #connectChecked(Context) */
    public static NPatchRemoteClient connectChecked(
            Context context, String modulePackageName, String authority) {
        long deadline = RemoteManagerConnection.deadline();
        NPatchRemoteClient client = clientFor(context, modulePackageName, authority);
        return RemoteManagerConnection.await(client.checkConnection(deadline), deadline);
    }

    /** Async variant of {@link #connectChecked(Context)}. */
    public static CompletableFuture<NPatchRemoteClient> connectCheckedAsync(Context context) {
        return connectCheckedAsync(context, context.getPackageName(), DEFAULT_AUTHORITY);
    }

    /** @see #connectCheckedAsync(Context) */
    public static CompletableFuture<NPatchRemoteClient> connectCheckedAsync(
            Context context, String modulePackageName, String authority) {
        try {
            return expose(clientFor(context, modulePackageName, authority)
                    .checkConnection(RemoteManagerConnection.deadline()));
        } catch (RuntimeException failure) {
            return failedConnection(failure);
        }
    }

    private CompletableFuture<NPatchRemoteClient> checkConnection(long deadline) {
        return connection.open(deadline).thenCompose(service -> RemoteManagerConnection.submit(() -> {
            long version = service.getFrameworkVersionCode();
            if (!connection.isCurrent(service)) {
                throw new IllegalStateException("NPatch remote service disconnected during version check");
            }
            if (version < MIN_MANAGER_VERSION) {
                throw new IncompatibleManagerException(version, MIN_MANAGER_VERSION);
            }
            return this;
        }, deadline));
    }

    private static CompletableFuture<NPatchRemoteClient> failedConnection(RuntimeException failure) {
        CompletableFuture<NPatchRemoteClient> result = new CompletableFuture<>();
        result.completeExceptionally(failure);
        return result;
    }

    private static CompletableFuture<NPatchRemoteClient> expose(CompletableFuture<NPatchRemoteClient> task) {
        return task.handleAsync((client, failure) -> {
            if (failure != null) {
                throw failure instanceof CompletionException
                        ? (CompletionException) failure : new CompletionException(failure);
            }
            return client;
        });
    }

    public static IXposedService connectService(Context context, String modulePackageName) {
        return connectService(context, modulePackageName, DEFAULT_AUTHORITY);
    }

    public static IXposedService connectService(
            Context context,
            String modulePackageName,
            String authority
    ) {
        return clientFor(context, modulePackageName, authority).getService();
    }

    public static boolean isAvailable(Context context) {
        return isAvailable(context, DEFAULT_AUTHORITY);
    }

    public static boolean isAvailable(Context context, String authority) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(authority, "authority");
        return context.getPackageManager().resolveContentProvider(authority, 0) != null;
    }

    /**
     * Diagnoses the connection status without throwing exceptions.
     *
     * <p>Returns a {@link RemoteStatus} that explains <em>why</em> the remote service is
     * or is not reachable. Use this to show actionable guidance in the module settings UI
     * instead of catching opaque exceptions from {@link #connect}.</p>
     *
     * <p>This method performs IPC and must not be called on the main thread.</p>
     *
     * @param context the application context
     * @return a {@link RemoteStatus} describing the current connection state
     */
    public static RemoteStatus probe(Context context) {
        return probe(context, context.getPackageName(), DEFAULT_AUTHORITY);
    }

    /**
     * Diagnoses the connection status for a specific module package and authority.
     *
     * @param context           the application context
     * @param modulePackageName the module package to probe
     * @param authority         the Manager ContentProvider authority
     * @return a {@link RemoteStatus} describing the current connection state
     */
    public static RemoteStatus probe(Context context, String modulePackageName, String authority) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(modulePackageName, "modulePackageName");
        Objects.requireNonNull(authority, "authority");

        if (context.getPackageManager().resolveContentProvider(authority, 0) == null) {
            return RemoteStatus.MANAGER_NOT_FOUND;
        }

        try {
            NPatchRemoteClient client = connect(context, modulePackageName, authority);
            if (client.connection.current() != null) {
                return RemoteStatus.READY;
            }
            return RemoteStatus.UNKNOWN_ERROR;
        } catch (SecurityException e) {
            String msg = e.getMessage();
            if (msg != null && msg.contains("rejected")) {
                return RemoteStatus.MODULE_NOT_CONFIGURED;
            }
            return RemoteStatus.DENIED;
        } catch (IllegalStateException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                return RemoteStatus.CONNECTION_TIMEOUT;
            }
            if (e.getMessage() != null && e.getMessage().contains("timed out")) {
                return RemoteStatus.CONNECTION_TIMEOUT;
            }
            return RemoteStatus.UNKNOWN_ERROR;
        } catch (Exception e) {
            return RemoteStatus.UNKNOWN_ERROR;
        }
    }

    public SharedPreferences getRemotePreferences(String group) {
        RemotePreferences remote = preferenceGroup(group);
        remote.ensureLoaded();
        return remote;
    }

    public void deleteRemotePreferences(String group) throws RemoteException {
        preferenceGroup(group).delete();
    }

    private RemotePreferences preferenceGroup(String group) {
        if (group.isEmpty() || group.equals(".") || group.equals("..")
                || group.indexOf('/') >= 0 || group.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Invalid preference group");
        }
        return preferences.computeIfAbsent(
                group.replaceAll("[^A-Za-z0-9_.-]", "_"),
                key -> new RemotePreferences(context, connection, modulePackageName, authority, key)
        );
    }

    public String[] listRemoteFiles() throws RemoteException {
        return requireService(connection, RemoteManagerConnection.deadline()).listRemoteFiles();
    }

    public ParcelFileDescriptor openRemoteFile(String name)
            throws RemoteException, FileNotFoundException {
        ParcelFileDescriptor descriptor = requireService(connection, RemoteManagerConnection.deadline())
                .openRemoteFile(name);
        if (descriptor == null) {
            throw new FileNotFoundException(name);
        }
        return descriptor;
    }

    public boolean deleteRemoteFile(String name) throws RemoteException {
        return requireService(connection, RemoteManagerConnection.deadline()).deleteRemoteFile(name);
    }

    /**
     * Returns the underlying {@link IXposedService} binder interface.
     *
     * <p>Allows advanced module apps to invoke standard API 102 methods directly (such as
     * querying scope, inspecting running targets, or requesting hot reload) over the
     * authenticated Manager connection.</p>
     *
     * @return the raw {@link IXposedService} instance
     */
    public IXposedService getService() {
        long deadline = RemoteManagerConnection.deadline();
        return RemoteManagerConnection.await(connection.open(deadline), deadline);
    }

    private static IXposedService requireService(RemoteManagerConnection connection, long deadline)
            throws RemoteException {
        try {
            return RemoteManagerConnection.await(connection.open(deadline), deadline);
        } catch (IllegalStateException exception) {
            RemoteException failure = new RemoteException(exception.getMessage());
            failure.initCause(exception);
            throw failure;
        }
    }

    private static final class RemotePreferences implements SharedPreferences {
        private static final ExecutorService EXECUTOR =
                Executors.newFixedThreadPool(2, runnable -> {
                    Thread thread = new Thread(runnable, "NPatch-RemoteApi");
                    thread.setDaemon(true);
                    return thread;
                });
        private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

        private final Context context;
        private final RemoteManagerConnection connection;
        private final String group;
        private final Uri prefUri;
        private final Set<OnSharedPreferenceChangeListener> listeners =
                Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final ArrayDeque<PreferenceDiff> pendingApplies = new ArrayDeque<>();
        private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> initialLoad;
        private IXposedService initialService;
        private volatile IXposedService observedService;
        private ContentObserver observer;
        private boolean refreshQueued;
        private Map<String, Object> confirmedValues = Collections.emptyMap();
        private volatile Map<String, Object> values = Collections.emptyMap();

        RemotePreferences(
                Context context,
                RemoteManagerConnection connection,
                String modulePackageName,
                String authority,
                String group
        ) {
            this.context = context;
            this.connection = connection;
            this.group = group;
            prefUri = Uri.parse("content://" + authority + "/pref/" + modulePackageName + "/" + group);
        }

        private void ensureLoaded() {
            long deadline = RemoteManagerConnection.deadline();
            try {
                IXposedService service = requireService(connection, deadline);
                await(load(service), deadline, null);
            } catch (RemoteException exception) {
                throw new IllegalStateException("Cannot read NPatch remote preferences", exception);
            }
        }

        private synchronized CompletableFuture<Void> load(IXposedService service) {
            if (!connection.isCurrent(service)) {
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RemoteException("NPatch remote service disconnected before reading"));
                return failed;
            }
            if (initialService != service || initialLoad == null || initialLoad.isCompletedExceptionally()
                    || (initialLoad.isDone() && observedService != service)) {
                initialService = service;
                initialLoad = enqueue(() -> reloadFromRemote(service));
            }
            return initialLoad;
        }

        private synchronized void disconnect(IXposedService service) {
            if (initialService == service) {
                initialService = null;
                initialLoad = null;
            }
            enqueue(() -> {
                if (observedService == service) {
                    closeObserver();
                }
            });
        }

        private void observe(IXposedService service) {
            if (observedService == service) {
                return;
            }
            closeObserver();
            ContentObserver candidate = new ContentObserver(MAIN_HANDLER) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    reloadFromRemoteAsync(service);
                }

                @Override
                public void onChange(boolean selfChange) {
                    reloadFromRemoteAsync(service);
                }
            };
            try {
                context.getContentResolver().registerContentObserver(prefUri, false, candidate);
                observer = candidate;
                observedService = service;
            } catch (RuntimeException ignored) {
            }
        }

        private void closeObserver() {
            if (observer == null) {
                return;
            }
            try {
                context.getContentResolver().unregisterContentObserver(observer);
            } catch (RuntimeException ignored) {
            } finally {
                observer = null;
                observedService = null;
            }
        }

        private void delete() throws RemoteException {
            long deadline = RemoteManagerConnection.deadline();
            WritePermit permit = new WritePermit(deadline);
            CompletableFuture<Void> task;
            synchronized (this) {
                IXposedService queuedOn = connection.current();
                task = enqueue(() -> {
                    IXposedService service = writeService(queuedOn, deadline, false);
                    Bundle request = new PreferenceDiff(true, Collections.emptySet(), Collections.emptyMap()).toBundle();
                    permit.beginDispatch();
                    try {
                        service.updateRemotePreferences(group, request);
                    } catch (IllegalStateException exception) {
                        throw remoteWriteFailure(exception);
                    } catch (RemoteException exception) {
                        reloadFromRemoteAsync(service);
                        throw exception;
                    }
                    synchronized (this) {
                        if (initialService == service && initialLoad != null && initialLoad.isDone()) {
                            initialLoad = null;
                        }
                        confirmedValues = Collections.emptyMap();
                        showProjectedValues();
                    }
                });
            }
            await(task, deadline, permit);
        }

        private static RemoteException remoteWriteFailure(IllegalStateException exception) {
            RemoteException failure = new RemoteException(exception.getMessage());
            failure.initCause(exception);
            return failure;
        }

        private synchronized void reloadFromRemoteAsync(IXposedService service) {
            if (refreshQueued || !connection.isCurrent(service)) {
                return;
            }
            refreshQueued = true;
            enqueue(() -> {
                synchronized (this) {
                    refreshQueued = false;
                }
                reloadFromRemote(service);
            });
        }

        @SuppressWarnings("unchecked")
        private void reloadFromRemote(IXposedService service) throws RemoteException {
            if (!connection.isCurrent(service)) {
                throw new RemoteException("NPatch remote service disconnected before reading");
            }
            observe(service);
            Bundle result = service.requestRemotePreferences(group);
            Serializable map = result == null ? null : result.getSerializable("map");
            synchronized (this) {
                if (!connection.isCurrent(service)) {
                    throw new RemoteException("NPatch remote service disconnected during reading");
                }
                confirmedValues = map instanceof Map<?, ?>
                        ? immutableCopy((Map<String, Object>) map)
                        : Collections.emptyMap();
                showProjectedValues();
            }
        }

        @FunctionalInterface
        private interface RemoteOperation {
            void run() throws RemoteException;
        }

        // Enqueue under the group lock so publication and the remote execution order agree.
        private CompletableFuture<Void> enqueue(RemoteOperation operation) {
            CompletableFuture<Void> next = tail.thenRunAsync(() -> {
                try {
                    operation.run();
                } catch (RemoteException exception) {
                    throw new CompletionException(exception);
                }
            }, EXECUTOR);
            tail = next.handle((ignored, failure) -> null);
            return next;
        }

        private static void requireTime(long deadline) throws RemoteException {
            if (deadline - System.nanoTime() <= 0) {
                throw new RemoteException("NPatch remote preferences timed out before sending");
            }
        }

        private IXposedService writeService(IXposedService queuedOn, long deadline, boolean optimistic)
                throws RemoteException {
            if (!optimistic || queuedOn == null) {
                requireTime(deadline);
            }
            if (queuedOn != null) {
                if (!connection.isCurrent(queuedOn)) {
                    throw new RemoteException("NPatch remote service disconnected before writing");
                }
                return queuedOn;
            }
            IXposedService service = requireService(connection, deadline);
            requireTime(deadline);
            return service;
        }

        private static final class WritePermit {
            private enum State { QUEUED, DISPATCHING, CANCELLED }

            private final long deadline;
            private State state = State.QUEUED;

            WritePermit(long deadline) {
                this.deadline = deadline;
            }

            synchronized void beginDispatch() throws RemoteException {
                if (state == State.QUEUED && deadline - System.nanoTime() > 0) {
                    state = State.DISPATCHING;
                    return;
                }
                cancelBeforeDispatch();
                throw new RemoteException("NPatch remote preferences write expired or cancelled before sending");
            }

            synchronized boolean cancelBeforeDispatch() {
                if (state == State.DISPATCHING) {
                    return false;
                }
                state = State.CANCELLED;
                return true;
            }
        }

        private static void await(CompletableFuture<Void> task, long deadline, WritePermit permit)
                throws RemoteException {
            try {
                task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw incompleteWait(permit, "wait interrupted");
            } catch (TimeoutException exception) {
                throw incompleteWait(permit, "timed out");
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RemoteException) {
                    throw (RemoteException) cause;
                }
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                throw new CompletionException(cause);
            }
        }

        private static RemoteException incompleteWait(WritePermit permit, String reason) {
            String detail = "";
            if (permit != null) {
                detail = permit.cancelBeforeDispatch() ? " before sending" : " after dispatch; result unknown";
            }
            return new RemoteException("NPatch remote preferences " + reason + detail);
        }

        @Override
        public Map<String, ?> getAll() {
            return new TreeMap<>(values);
        }

        @Override
        public String getString(String key, String defaultValue) {
            Object value = values.get(key);
            return value == null ? defaultValue : (String) value;
        }

        @SuppressWarnings("unchecked")
        @Override
        public Set<String> getStringSet(String key, Set<String> defaultValues) {
            Object value = values.get(key);
            return value == null
                    ? defaultValues
                    : new HashSet<>((Set<String>) value);
        }

        @Override
        public int getInt(String key, int defaultValue) {
            Object value = values.get(key);
            return value == null ? defaultValue : (Integer) value;
        }

        @Override
        public long getLong(String key, long defaultValue) {
            Object value = values.get(key);
            return value == null ? defaultValue : (Long) value;
        }

        @Override
        public float getFloat(String key, float defaultValue) {
            Object value = values.get(key);
            return value == null ? defaultValue : (Float) value;
        }

        @Override
        public boolean getBoolean(String key, boolean defaultValue) {
            Object value = values.get(key);
            return value == null ? defaultValue : (Boolean) value;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new RemoteEditor();
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener
        ) {
            if (listener != null) {
                listeners.add(listener);
            }
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener
        ) {
            if (listener != null) {
                listeners.remove(listener);
            }
        }

        private synchronized CompletableFuture<Void> write(PreferenceDiff diff, WritePermit permit, long deadline) {
            if (diff == null) {
                return tail;
            }
            IXposedService queuedOn = connection.current();
            CompletableFuture<Void> task = enqueue(() -> writeToRemote(diff, permit, deadline, queuedOn));
            if (permit == null) {
                pendingApplies.addLast(diff);
                Map<String, Object> updated = new HashMap<>(values);
                diff.applyTo(updated);
                showValues(updated);
            }
            return task;
        }

        private void writeToRemote(PreferenceDiff diff, WritePermit permit, long deadline,
                                   IXposedService queuedOn) throws RemoteException {
            boolean optimistic = permit == null;
            IXposedService service = null;
            boolean acknowledged = false;
            boolean dispatched = false;
            try {
                service = writeService(queuedOn, deadline, optimistic);
                Bundle request = diff.toBundle();
                if (permit != null) {
                    permit.beginDispatch();
                }
                dispatched = true;
                service.updateRemotePreferences(group, request);
                acknowledged = true;
            } catch (IllegalStateException exception) {
                throw remoteWriteFailure(exception);
            } catch (RemoteException exception) {
                if (dispatched) {
                    reloadFromRemoteAsync(service);
                }
                throw exception;
            } finally {
                synchronized (this) {
                    if (optimistic) {
                        pendingApplies.removeFirst();
                    }
                    if (acknowledged) {
                        Map<String, Object> updated = new HashMap<>(confirmedValues);
                        diff.applyTo(updated);
                        confirmedValues = updated;
                    }
                    if (!optimistic || !acknowledged) {
                        showProjectedValues();
                    }
                }
            }
        }

        private void showProjectedValues() {
            Map<String, Object> projected = new HashMap<>(confirmedValues);
            for (PreferenceDiff diff : pendingApplies) {
                diff.applyTo(projected);
            }
            showValues(projected);
        }

        private void showValues(Map<String, Object> updated) {
            Map<String, Object> previous = values;
            values = immutableCopy(updated);
            if (listeners.isEmpty()) {
                return;
            }
            Set<String> changed = new HashSet<>(previous.keySet());
            changed.addAll(updated.keySet());
            changed.removeIf(key -> Objects.equals(previous.get(key), updated.get(key)));
            if (changed.isEmpty()) {
                return;
            }
            List<OnSharedPreferenceChangeListener> snapshot = new ArrayList<>(listeners);
            MAIN_HANDLER.post(() -> {
                for (String key : changed) {
                    for (OnSharedPreferenceChangeListener listener : snapshot) {
                        listener.onSharedPreferenceChanged(this, key);
                    }
                }
            });
        }

        private static Map<String, Object> immutableCopy(Map<String, Object> source) {
            Map<String, Object> copy = new HashMap<>();
            source.forEach((key, value) -> {
                if (value instanceof Set<?>) {
                    copy.put(key, new HashSet<>((Set<?>) value));
                } else {
                    copy.put(key, value);
                }
            });
            return Collections.unmodifiableMap(copy);
        }

        private static final class PreferenceDiff {
            private final boolean clear;
            private final HashSet<String> deletes;
            private final HashMap<String, Object> puts;

            PreferenceDiff(boolean clear, Set<String> deletes, Map<String, Object> puts) {
                this.clear = clear;
                this.deletes = new HashSet<>(deletes);
                this.puts = new HashMap<>(puts);
            }

            void applyTo(Map<String, Object> target) {
                if (clear) {
                    target.clear();
                }
                for (String key : deletes) {
                    target.remove(key);
                }
                puts.forEach((key, value) -> {
                    if (key != null) {
                        target.put(key, value);
                    }
                });
            }

            Bundle toBundle() {
                Bundle diff = new Bundle();
                diff.putBoolean("clear", clear);
                diff.putBoolean("reportWriteFailure", true);
                diff.putSerializable("delete", deletes);
                diff.putSerializable("put", puts);
                return diff;
            }
        }

        private final class RemoteEditor implements Editor {
            private boolean clear;
            private final Set<String> deletes = new HashSet<>();
            private final Map<String, Object> puts = new HashMap<>();

            private Editor put(String key, Object value) {
                if (value == null) {
                    return remove(key);
                }
                deletes.remove(key);
                puts.put(key, value);
                return this;
            }

            @Override
            public Editor putString(String key, String value) {
                return put(key, value);
            }

            @Override
            public Editor putStringSet(String key, Set<String> value) {
                return put(key, value == null ? null : new HashSet<>(value));
            }

            @Override
            public Editor putInt(String key, int value) {
                return put(key, value);
            }

            @Override
            public Editor putLong(String key, long value) {
                return put(key, value);
            }

            @Override
            public Editor putFloat(String key, float value) {
                return put(key, value);
            }

            @Override
            public Editor putBoolean(String key, boolean value) {
                return put(key, value);
            }

            @Override
            public Editor remove(String key) {
                puts.remove(key);
                deletes.add(key);
                return this;
            }

            @Override
            public Editor clear() {
                clear = true;
                return this;
            }

            @Override
            public boolean commit() {
                long deadline = RemoteManagerConnection.deadline();
                PreferenceDiff diff = buildDiff();
                WritePermit permit = diff == null ? null : new WritePermit(deadline);
                try {
                    await(write(diff, permit, deadline), deadline, permit);
                    return true;
                } catch (RemoteException exception) {
                    return false;
                }
            }

            @Override
            public void apply() {
                PreferenceDiff diff = buildDiff();
                if (diff != null) {
                    write(diff, null, RemoteManagerConnection.deadline());
                }
            }

            private PreferenceDiff buildDiff() {
                if (!clear && deletes.isEmpty() && puts.isEmpty()) {
                    return null;
                }
                return new PreferenceDiff(clear, deletes, puts);
            }
        }
    }
}
