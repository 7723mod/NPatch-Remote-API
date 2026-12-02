package top.nkbe.npatch.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.os.IBinder;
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
import java.util.concurrent.Future;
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

    private static final String METHOD_GET_REMOTE_SERVICE = "getRemoteService";
    private static final String KEY_MODULE_PACKAGE = "modulePackageName";
    private static final String KEY_BINDER = "binder";
    private static final long CONNECT_TIMEOUT_SECONDS = 3;

    /**
     * Minimum NPatch Manager version code required by this SDK version.
     * Corresponds to NPatch v1.0.7 which introduced the Remote API provider.
     */
    public static final long MIN_MANAGER_VERSION = 10700;
    private static final ExecutorService CONNECTION_EXECUTOR =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "NPatch-RemoteConnect");
                thread.setDaemon(true);
                return thread;
            });

    private static final Map<String, NPatchRemoteClient> CLIENT_CACHE = new ConcurrentHashMap<>();

    private final Context context;
    private final String modulePackageName;
    private final String authority;
    private final IXposedService service;
    private final Map<String, RemotePreferences> preferences = new ConcurrentHashMap<>();

    private NPatchRemoteClient(
            Context context,
            IXposedService service,
            String modulePackageName,
            String authority
    ) {
        this.context = context;
        this.service = service;
        this.modulePackageName = modulePackageName;
        this.authority = authority;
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
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(modulePackageName, "modulePackageName");
        Objects.requireNonNull(authority, "authority");
        String cacheKey = authority + ":" + modulePackageName;
        NPatchRemoteClient cached = CLIENT_CACHE.get(cacheKey);
        if (cached != null && cached.service.asBinder().isBinderAlive()) {
            return cached;
        }
        Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        IXposedService service = connectService(appContext, modulePackageName, authority);
        NPatchRemoteClient client = new NPatchRemoteClient(appContext, service, modulePackageName, authority);
        try {
            service.asBinder().linkToDeath(() -> CLIENT_CACHE.remove(cacheKey, client), 0);
        } catch (RemoteException ignored) {
        }
        CLIENT_CACHE.put(cacheKey, client);
        return client;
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
        return CompletableFuture.supplyAsync(
                () -> connect(context, modulePackageName, authority),
                CONNECTION_EXECUTOR
        );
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
        NPatchRemoteClient client = connect(context, modulePackageName, authority);
        try {
            long managerVersion = client.service.getFrameworkVersionCode();
            if (managerVersion < MIN_MANAGER_VERSION) {
                throw new IncompatibleManagerException(managerVersion, MIN_MANAGER_VERSION);
            }
        } catch (RemoteException e) {
            throw new IncompatibleManagerException(0, MIN_MANAGER_VERSION);
        }
        return client;
    }

    /** Async variant of {@link #connectChecked(Context)}. */
    public static CompletableFuture<NPatchRemoteClient> connectCheckedAsync(Context context) {
        return connectCheckedAsync(context, context.getPackageName(), DEFAULT_AUTHORITY);
    }

    /** @see #connectCheckedAsync(Context) */
    public static CompletableFuture<NPatchRemoteClient> connectCheckedAsync(
            Context context, String modulePackageName, String authority) {
        return CompletableFuture.supplyAsync(
                () -> connectChecked(context, modulePackageName, authority),
                CONNECTION_EXECUTOR
        );
    }

    public static IXposedService connectService(Context context, String modulePackageName) {
        return connectService(context, modulePackageName, DEFAULT_AUTHORITY);
    }

    public static IXposedService connectService(
            Context context,
            String modulePackageName,
            String authority
    ) {
        IBinder binder = requestBinder(
                context,
                METHOD_GET_REMOTE_SERVICE,
                modulePackageName,
                authority
        );
        IXposedService service = IXposedService.Stub.asInterface(binder);
        if (service == null) {
            throw new IllegalStateException("NPatch remote service returned an invalid binder");
        }
        return service;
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
            if (client.service.asBinder().isBinderAlive()) {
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
                key -> new RemotePreferences(context, service, modulePackageName, authority, key)
        );
    }

    public String[] listRemoteFiles() throws RemoteException {
        return service.listRemoteFiles();
    }

    public ParcelFileDescriptor openRemoteFile(String name)
            throws RemoteException, FileNotFoundException {
        ParcelFileDescriptor descriptor = service.openRemoteFile(name);
        if (descriptor == null) {
            throw new FileNotFoundException(name);
        }
        return descriptor;
    }

    public boolean deleteRemoteFile(String name) throws RemoteException {
        return service.deleteRemoteFile(name);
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
        return service;
    }

    private static IBinder requestBinder(
            Context context,
            String method,
            String modulePackageName,
            String authority
    ) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(modulePackageName, "modulePackageName");
        Objects.requireNonNull(authority, "authority");
        if (authority.isBlank()) {
            throw new IllegalArgumentException("authority is empty");
        }
        Bundle extras = new Bundle();
        extras.putString(KEY_MODULE_PACKAGE, modulePackageName);
        extras.putBinder("clientToken", new android.os.Binder());
        Future<Bundle> call = CONNECTION_EXECUTOR.submit(
                () -> context.getContentResolver().call(
                        Uri.parse("content://" + authority),
                        method,
                        null,
                        extras
                )
        );
        Bundle result;
        try {
            result = call.get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException exception) {
            call.cancel(true);
            throw new IllegalStateException("NPatch remote service connection timed out", exception);
        } catch (InterruptedException exception) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("NPatch remote service connection interrupted", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof SecurityException) {
                throw (SecurityException) cause;
            }
            throw new IllegalStateException("NPatch remote service is unavailable", cause);
        }
        IBinder binder = result == null ? null : result.getBinder(KEY_BINDER);
        if (binder == null) {
            throw new SecurityException(
                    "NPatch rejected the remote service request for " + modulePackageName);
        }
        return binder;
    }

    private static final class RemotePreferences implements SharedPreferences {
        private static final long IPC_WAIT_NANOS = TimeUnit.SECONDS.toNanos(3);
        private static final int APPLY_BATCH_WINDOW = 16;
        private static final ExecutorService EXECUTOR =
                Executors.newFixedThreadPool(3, runnable -> {
                    Thread thread = new Thread(runnable, "NPatch-RemoteApi");
                    thread.setDaemon(true);
                    return thread;
                });
        private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

        private final Context context;
        private final IXposedService service;
        private final String group;
        private final Uri prefUri;
        private final ContentObserver observer;
        private final Set<OnSharedPreferenceChangeListener> listeners =
                Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final ArrayDeque<PendingApply> pendingApplies = new ArrayDeque<>();
        private PendingApply mergeableApply;
        private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> initialLoad;
        private boolean observing;
        private boolean refreshQueued;
        private Map<String, Object> confirmedValues = Collections.emptyMap();
        private volatile Map<String, Object> values = Collections.emptyMap();

        RemotePreferences(
                Context context,
                IXposedService service,
                String modulePackageName,
                String authority,
                String group
        ) {
            this.context = context;
            this.service = service;
            this.group = group;
            prefUri = Uri.parse("content://" + authority + "/pref/" + modulePackageName + "/" + group);
            observer = new ContentObserver(MAIN_HANDLER) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    reloadFromRemoteAsync();
                }

                @Override
                public void onChange(boolean selfChange) {
                    reloadFromRemoteAsync();
                }
            };
        }

        private void ensureLoaded() {
            long deadline = System.nanoTime() + IPC_WAIT_NANOS;
            CompletableFuture<Void> task;
            synchronized (this) {
                if (initialLoad == null || initialLoad.isCompletedExceptionally()) {
                    initialLoad = enqueue(() -> {
                        if (!observing) {
                            try {
                                context.getContentResolver().registerContentObserver(prefUri, false, observer);
                                observing = true;
                            } catch (RuntimeException ignored) {
                            }
                        }
                        try {
                            reloadFromRemote();
                        } catch (RemoteException | RuntimeException failure) {
                            close();
                            throw failure;
                        }
                    });
                }
                task = initialLoad;
            }
            try {
                await(task, deadline, null);
            } catch (RemoteException exception) {
                throw new IllegalStateException("Cannot read NPatch remote preferences", exception);
            }
        }

        private void close() {
            if (!observing) {
                return;
            }
            observing = false;
            try {
                context.getContentResolver().unregisterContentObserver(observer);
            } catch (RuntimeException ignored) {
            }
        }

        private void delete() throws RemoteException {
            long deadline = System.nanoTime() + IPC_WAIT_NANOS;
            WritePermit permit = new WritePermit(deadline);
            CompletableFuture<Void> task;
            synchronized (this) {
                task = enqueue(() -> {
                    Bundle request = new PreferenceDiff(true, Collections.emptySet(), Collections.emptyMap()).toBundle();
                    permit.beginDispatch();
                    try {
                        service.updateRemotePreferences(group, request);
                    } catch (IllegalStateException exception) {
                        throw remoteWriteFailure(exception);
                    }
                    synchronized (this) {
                        initialLoad = null;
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

        private synchronized void reloadFromRemoteAsync() {
            if (refreshQueued) {
                return;
            }
            refreshQueued = true;
            enqueue(() -> {
                synchronized (this) {
                    refreshQueued = false;
                }
                reloadFromRemote();
            });
        }

        @SuppressWarnings("unchecked")
        private void reloadFromRemote() throws RemoteException {
            Bundle result = service.requestRemotePreferences(group);
            Serializable map = result == null ? null : result.getSerializable("map");
            synchronized (this) {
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

        private static final class PendingApply {
            final PreferenceDiff diff;

            PendingApply(PreferenceDiff diff) {
                this.diff = diff;
            }
        }

        private synchronized CompletableFuture<Void> write(PreferenceDiff diff, WritePermit permit) {
            if (diff == null) {
                mergeableApply = null;
                return tail;
            }
            if (permit != null) {
                return enqueue(() -> writeToRemote(diff, permit));
            }

            if (mergeableApply == null || pendingApplies.size() < APPLY_BATCH_WINDOW
                    || !service.asBinder().isBinderAlive() || !mergeableApply.diff.mergeIfSmall(diff)) {
                PendingApply apply = new PendingApply(diff);
                pendingApplies.addLast(apply);
                enqueue(() -> sendApply(apply));
                mergeableApply = apply;
            }

            Map<String, Object> updated = new HashMap<>(values);
            diff.applyTo(updated);
            showValues(updated);
            return tail;
        }

        private void sendApply(PendingApply apply) throws RemoteException {
            synchronized (this) {
                if (mergeableApply == apply) {
                    mergeableApply = null;
                }
            }
            writeToRemote(apply.diff, null);
        }

        private void writeToRemote(PreferenceDiff diff, WritePermit permit) throws RemoteException {
            boolean optimistic = permit == null;
            boolean acknowledged = false;
            try {
                Bundle request = diff.toBundle();
                if (permit != null) {
                    permit.beginDispatch();
                }
                service.updateRemotePreferences(group, request);
                acknowledged = true;
            } catch (IllegalStateException exception) {
                throw remoteWriteFailure(exception);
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
                long deadline = System.nanoTime() + IPC_WAIT_NANOS;
                PreferenceDiff diff = buildDiff();
                WritePermit permit = diff == null ? null : new WritePermit(deadline);
                try {
                    await(write(diff, permit), deadline, permit);
                    return true;
                } catch (RemoteException exception) {
                    return false;
                }
            }

            @Override
            public void apply() {
                PreferenceDiff diff = buildDiff();
                if (diff != null) {
                    write(diff, null);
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
