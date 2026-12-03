package top.nkbe.npatch.remote;

import android.content.Context;
import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.FileNotFoundException;
import java.io.Serializable;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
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
    private static final WeakValueCache<NPatchRemoteClient> CLIENT_CACHE = new WeakValueCache<>();

    private final Context context;
    private final String modulePackageName;
    private final String authority;
    private final RemoteManagerConnection connection;
    private final WeakValueCache<RemotePreferences> preferences = new WeakValueCache<>();

    private NPatchRemoteClient(
            Context context,
            String modulePackageName,
            String authority
    ) {
        this.context = context;
        this.modulePackageName = modulePackageName;
        this.authority = authority;
        this.connection = new RemoteManagerConnection(context, modulePackageName, authority,
                service -> preferences.values().forEach(group -> group.restore(service)),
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
        ApplicationInfo info = context.getApplicationInfo();
        if (info == null) {
            throw new IllegalArgumentException("context has no application info");
        }
        String key = info.uid + ":" + authority + ":" + modulePackageName;
        return CLIENT_CACHE.get(key, ignored ->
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
        return connection.open(deadline).thenCompose(service -> connection.version(service, deadline).thenApply(version -> {
            if (!connection.isCurrent(service)) {
                throw new IllegalStateException("NPatch remote service disconnected during version check");
            }
            if (version < MIN_MANAGER_VERSION) {
                throw new IncompatibleManagerException(version, MIN_MANAGER_VERSION);
            }
            return this;
        }));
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
        GroupObserver.releaseCollected();
        if (group == null || group.isEmpty() || group.equals(".") || group.equals("..")
                || group.indexOf('/') >= 0 || group.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Invalid preference group");
        }
        return preferences.get(
                group.replaceAll("[^A-Za-z0-9_.-]", "_"),
                key -> new RemotePreferences(this, key)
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

    private static final class GroupObserver extends ContentObserver {
        private static final ReferenceQueue<RemotePreferences> COLLECTED = new ReferenceQueue<>();
        private static final class Owner extends WeakReference<RemotePreferences> {
            final GroupObserver observer;

            Owner(RemotePreferences group, GroupObserver observer) {
                super(group, COLLECTED);
                this.observer = observer;
            }
        }

        private final Owner owner;
        private final ContentResolver resolver;
        private boolean released;

        GroupObserver(RemotePreferences group) {
            super(RemotePreferences.MAIN_HANDLER);
            owner = new Owner(group, this);
            resolver = group.context.getContentResolver();
        }

        @Override
        public void onChange(boolean selfChange) {
            RemotePreferences group = owner.get();
            if (group != null) {
                group.changed(this);
            } else {
                RemotePreferences.EXECUTOR.execute(this::release);
            }
        }

        synchronized void release() {
            if (released) return;
            released = true;
            owner.clear();
            try {
                resolver.unregisterContentObserver(this);
            } catch (RuntimeException ignored) {
            }
        }

        static void releaseCollected() {
            Owner first = (Owner) COLLECTED.poll();
            if (first != null) {
                RemotePreferences.EXECUTOR.execute(() -> {
                    Owner dead = first;
                    do {
                        dead.observer.release();
                    } while ((dead = (Owner) COLLECTED.poll()) != null);
                });
            }
        }
    }

    private static final class RemotePreferences implements SharedPreferences {
        private static final int APPLY_BATCH_WINDOW = 16;
        private static final ExecutorService EXECUTOR =
                Executors.newFixedThreadPool(3, runnable -> {
                    Thread thread = new Thread(runnable, "NPatch-RemoteApi");
                    thread.setDaemon(true);
                    return thread;
                });
        private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
        private static final Set<RemotePreferences> listeningGroups = ConcurrentHashMap.newKeySet();

        private final Context context;
        private final RemoteManagerConnection connection;
        private final String group;
        private final Uri prefUri;
        private final Set<OnSharedPreferenceChangeListener> listeners =
                Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final ArrayDeque<PendingApply> pendingApplies = new ArrayDeque<>();
        private PendingApply mergeableApply;
        private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> initialLoad;
        private IXposedService initialService;
        private IXposedService snapshotService;
        private volatile boolean hasSnapshot;
        private boolean refreshNeeded;
        private volatile IXposedService observedService;
        private volatile GroupObserver observer;
        private boolean refreshQueued;
        private Map<String, Object> confirmedValues = Collections.emptyMap();
        private volatile Map<String, Object> values = Collections.emptyMap();

        RemotePreferences(NPatchRemoteClient client, String group) {
            this.context = client.context;
            this.connection = client.connection;
            this.group = group;
            prefUri = Uri.parse("content://" + client.authority + "/pref/" + client.modulePackageName + "/" + group);
        }

        private void ensureLoaded() {
            long deadline = RemoteManagerConnection.deadline();
            if (hasSnapshot && connection.current() == null) {
                // Serve the last published snapshot while the connection is restored in the background.
                connection.open(deadline);
                return;
            }
            try {
                IXposedService service = requireService(connection, deadline);
                await(load(service), deadline, null);
            } catch (RemoteException exception) {
                throw new IllegalStateException("Cannot read NPatch remote preferences", exception);
            }
        }

        private synchronized void restore(IXposedService service) {
            if (hasSnapshot) {
                load(service);
            }
        }

        private synchronized boolean needsSnapshot(IXposedService service) {
            return snapshotService != service || refreshNeeded || observedService != service;
        }

        private synchronized CompletableFuture<Void> load(IXposedService service) {
            if (!connection.isCurrent(service)) {
                CompletableFuture<Void> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RemoteException("NPatch remote service disconnected before reading"));
                return failed;
            }
            if (initialService != service || initialLoad == null || initialLoad.isCompletedExceptionally()
                    || (initialLoad.isDone() && needsSnapshot(service))) {
                initialService = service;
                initialLoad = enqueue(() -> {
                    if (needsSnapshot(service)) reloadFromRemote(service);
                });
            }
            return initialLoad;
        }

        private synchronized void disconnect(IXposedService service) {
            discardQueuedApplies(service);
            if (snapshotService == service) {
                snapshotService = null;
            }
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
            GroupObserver candidate = new GroupObserver(this);
            try {
                context.getContentResolver().registerContentObserver(prefUri, false, candidate);
                observer = candidate;
                observedService = service;
            } catch (RuntimeException ignored) {
            }
        }

        private synchronized void changed(GroupObserver source) {
            if (source == observer) {
                reloadFromRemoteAsync(observedService);
            }
        }

        private void closeObserver() {
            if (observer == null) {
                return;
            }
            GroupObserver old = observer;
            observer = null;
            observedService = null;
            old.release();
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
                        snapshotService = null;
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
            synchronized (this) {
                refreshNeeded = true;
            }
            observe(service);
            Map<String, Object> snapshot;
            try {
                Bundle result = service.requestRemotePreferences(group);
                Serializable map = result == null ? null : result.getSerializable("map");
                if (!(map instanceof Map<?, ?>)) {
                    throw new RemoteException("NPatch remote preferences returned an invalid snapshot");
                }
                snapshot = immutableCopy((Map<String, Object>) map);
            } catch (RemoteException | RuntimeException failure) {
                if (!hasSnapshot) closeObserver();
                throw failure;
            }
            synchronized (this) {
                synchronized (connection) {
                    if (!connection.isCurrent(service)) {
                        throw new RemoteException("NPatch remote service disconnected during reading");
                    }
                    confirmedValues = snapshot;
                    snapshotService = service;
                    refreshNeeded = false;
                }
                showProjectedValues();
                hasSnapshot = true;
            }
        }

        @FunctionalInterface
        private interface RemoteOperation {
            void run() throws RemoteException;
        }

        // Enqueue under the group lock so publication and the remote execution order agree.
        private CompletableFuture<Void> enqueue(RemoteOperation operation) {
            mergeableApply = null;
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
            IXposedService service = queuedOn;
            if (service != null) {
                if (!connection.isCurrent(service)) {
                    throw new RemoteException("NPatch remote service disconnected before writing");
                }
            } else {
                service = requireService(connection, deadline);
                requireTime(deadline);
            }
            boolean needsBaseline;
            synchronized (this) {
                needsBaseline = hasSnapshot && snapshotService != service;
            }
            if (needsBaseline) reloadFromRemote(service);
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
        public synchronized void registerOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener
        ) {
            if (listener != null) {
                listeners.add(listener);
                listeningGroups.add(this);
            }
        }

        @Override
        public synchronized void unregisterOnSharedPreferenceChangeListener(
                OnSharedPreferenceChangeListener listener
        ) {
            if (listener != null) {
                listeners.remove(listener);
                if (listeners.isEmpty()) listeningGroups.remove(this);
            }
        }

        private static final class PendingApply {
            final IXposedService queuedOn;
            PreferenceDiff diff;
            boolean dispatched;
            boolean cancelled;

            PendingApply(IXposedService queuedOn, PreferenceDiff diff) {
                this.queuedOn = queuedOn;
                this.diff = diff;
            }
        }

        private synchronized CompletableFuture<Void> write(PreferenceDiff diff, WritePermit permit, long deadline) {
            if (diff == null) {
                mergeableApply = null;
                return tail;
            }
            IXposedService queuedOn = connection.current();
            if (permit != null) {
                return enqueue(() -> writeToRemote(diff, permit, deadline, queuedOn, null));
            }

            if (queuedOn == null || mergeableApply == null || mergeableApply.queuedOn != queuedOn
                    || pendingApplies.size() < APPLY_BATCH_WINDOW || !mergeableApply.diff.mergeIfSmall(diff)) {
                PendingApply apply = new PendingApply(queuedOn, diff);
                pendingApplies.addLast(apply);
                enqueue(() -> sendApply(apply, deadline));
                mergeableApply = apply;
            }

            Map<String, Object> updated = new HashMap<>(values);
            diff.applyTo(updated);
            showValues(updated);
            return tail;
        }

        private void sendApply(PendingApply apply, long deadline) throws RemoteException {
            PreferenceDiff diff;
            synchronized (this) {
                if (apply.cancelled) {
                    return;
                }
                if (mergeableApply == apply) {
                    mergeableApply = null;
                }
                diff = apply.diff;
            }
            writeToRemote(diff, null, deadline, apply.queuedOn, apply);
        }

        private synchronized void discardQueuedApplies(IXposedService service) {
            boolean discarded = pendingApplies.removeIf(apply -> {
                if (apply.queuedOn != service || apply.dispatched) {
                    return false;
                }
                apply.cancelled = true;
                apply.diff = null;
                if (mergeableApply == apply) {
                    mergeableApply = null;
                }
                return true;
            });
            if (discarded) {
                showProjectedValues();
            }
        }

        private void writeToRemote(PreferenceDiff diff, WritePermit permit, long deadline,
                                   IXposedService queuedOn, PendingApply apply) throws RemoteException {
            IXposedService service = null;
            boolean acknowledged = false;
            boolean dispatched = false;
            try {
                service = writeService(queuedOn, deadline, apply != null);
                Bundle request = diff.toBundle();
                if (permit != null) {
                    permit.beginDispatch();
                } else {
                    synchronized (this) {
                        if (apply.cancelled) {
                            return;
                        }
                        if (!connection.isCurrent(service)) {
                            throw new RemoteException("NPatch remote service disconnected before writing");
                        }
                        if (queuedOn == null) requireTime(deadline);
                        apply.dispatched = true;
                    }
                }
                dispatched = true;
                service.updateRemotePreferences(group, request);
                acknowledged = true;
            } catch (IllegalStateException exception) {
                throw remoteWriteFailure(exception);
            } catch (RemoteException exception) {
                if (dispatched) {
                    reloadFromRemoteAsync(service);
                } else if (apply != null && queuedOn != null && !connection.isCurrent(queuedOn)) {
                    discardQueuedApplies(queuedOn);
                }
                throw exception;
            } finally {
                synchronized (this) {
                    if (apply != null && !apply.cancelled) {
                        pendingApplies.removeFirst();
                    }
                    if (acknowledged) {
                        Map<String, Object> updated = new HashMap<>(confirmedValues);
                        diff.applyTo(updated);
                        confirmedValues = updated;
                    }
                    if (apply == null || (!acknowledged && !apply.cancelled)) {
                        showProjectedValues();
                    }
                }
            }
        }

        private void showProjectedValues() {
            Map<String, Object> projected = new HashMap<>(confirmedValues);
            for (PendingApply apply : pendingApplies) {
                apply.diff.applyTo(projected);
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
            // Leave room for Java serialization and the process-wide Binder buffer.
            private static final long MAX_MERGED_UNITS = 16 * 1024;

            private boolean clear;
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

            boolean mergeIfSmall(PreferenceDiff later) {
                long units = later.compactionUnits();
                if (units > MAX_MERGED_UNITS || (!later.clear && compactionUnits() + units > MAX_MERGED_UNITS)) {
                    return false;
                }
                if (later.clear) {
                    clear = true;
                    deletes.clear();
                    puts.clear();
                }
                for (String key : later.deletes) {
                    puts.remove(key);
                    deletes.add(key);
                }
                later.puts.forEach((key, value) -> {
                    deletes.remove(key);
                    puts.put(key, value);
                });
                return true;
            }

            private long compactionUnits() {
                long result = 128;
                for (String key : deletes) {
                    result += stringUnits(key);
                    if (result > MAX_MERGED_UNITS) {
                        return result;
                    }
                }
                for (Map.Entry<String, Object> entry : puts.entrySet()) {
                    result += stringUnits(entry.getKey());
                    Object value = entry.getValue();
                    if (value instanceof String) {
                        result += stringUnits((String) value);
                    } else if (value instanceof Set<?>) {
                        result += 64;
                        for (Object item : (Set<?>) value) {
                            if (item != null && !(item instanceof String)) {
                                return MAX_MERGED_UNITS + 1;
                            }
                            result += stringUnits((String) item);
                            if (result > MAX_MERGED_UNITS) {
                                return result;
                            }
                        }
                    } else if (value instanceof Boolean || value instanceof Integer
                            || value instanceof Long || value instanceof Float) {
                        result += 64;
                    } else {
                        return MAX_MERGED_UNITS + 1;
                    }
                    if (result > MAX_MERGED_UNITS) {
                        return result;
                    }
                }
                return result;
            }

            private static long stringUnits(String text) {
                return 32 + (text == null ? 0 : 3L * text.length());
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
