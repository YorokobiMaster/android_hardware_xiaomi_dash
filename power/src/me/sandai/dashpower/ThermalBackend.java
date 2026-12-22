/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import static me.sandai.dashpower.ThermalServiceContract.SERVICE_NAME;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.KeyguardManager;
import android.app.TaskStackListener;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.UserInfo;
import android.hardware.usb.UsbManager;
import android.os.BatteryManager;
import android.os.BatteryManagerInternal;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.ShellCallback;
import android.os.ShellCommand;
import android.os.UEventObserver;
import android.os.UserHandle;
import android.os.UserManager;
import android.telephony.TelephonyManager;
import android.util.Slog;
import android.view.Display;

import com.android.server.LocalServices;
import com.android.server.wm.ActivityTaskManagerInternal;

import me.sandai.dashpower.ThermalConfigStore.Config;
import me.sandai.power.ProfilePolicy;
import me.sandai.power.ThermalRequest;

import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** The thermal worker owns settings, foreground state, sysfs requests and power leases. */
final class ThermalBackend extends IDashThermalService.Stub {
    private static final String TAG = "DashThermal";
    private static final int WRITE_RETRY_MS = 1000;
    private static final File NODE = new File("/sys/class/thermal/thermal_message/sconfig");
    private static final File LOW_TEMP_CHARGE =
            new File("/sys/class/power_supply/battery/extreme_cold_chg");
    private static final File REVERSE_CHARGE =
            new File("/sys/class/power_supply/usb/otg_enable");
    private static final String POWER_KEEPER_PACKAGE = "com.miui.powerkeeper";
    private final Context context;
    private final Handler worker;
    private final MtkAppListClient appList;
    private final MtkThermalNotifier thermalNotifier;
    private final MtkPowerClient power;
    private final GamingPowerPolicy gamingPower;
    private final AppModePolicy appMode;
    private Runnable powerRefresh;
    private final UserManager users;
    private ThermalScenarioPolicy scenarios = ThermalScenarioPolicy.EMPTY;
    private final Map<Integer, Config> configs = new HashMap<>();
    private final Map<Integer, String> persistenceErrors = new HashMap<>();
    private final ThermalRequestState requests = new ThermalRequestState();
    private final Runnable[] retries = new Runnable[ThermalRequestState.RETRY_COUNT];
    private final AtomicLong generation = new AtomicLong();
    private final Runnable refresh = this::recompute;
    private final Runnable writeRetry = this::retryFailedWrite;
    private final CameraState cameras;
    private volatile boolean screenOn;
    private String lowTempChargeError = "";
    private String reverseChargeError = "";
    private final Runnable lowTempChargeRefresh = () -> {
        if (sampleLowTempCharge()) changed();
    };
    private final Runnable reverseChargeRefresh = () -> {
        if (sampleReverseCharge()) changed();
    };
    private final UEventObserver powerSupplyObserver = new UEventObserver() {
        @Override public void onUEvent(UEvent event) {
            String name = event.get("POWER_SUPPLY_NAME");
            if ("usb".equals(name)) {
                if (!worker.hasCallbacks(reverseChargeRefresh)) {
                    worker.postDelayed(reverseChargeRefresh, 1000);
                }
            } else if ("battery".equals(name) && !screenOn) {
                String status = event.get("POWER_SUPPLY_STATUS");
                if (lowTempCharge || status == null || "Charging".equals(status)) {
                    if (!worker.hasCallbacks(lowTempChargeRefresh)) {
                        worker.postDelayed(lowTempChargeRefresh, 1000);
                    }
                }
            }
        }
    };
    private volatile int currentUser;
    private boolean ready;
    private boolean forceNextRequest;
    private boolean writeRetryConsumed;
    private String lifecycleError = "not sampled";
    private String watcherError = "not started";
    private String cameraWatcherError = "not started";
    private int foregroundUser = -1;
    private String foregroundPackage = "";
    private String reason = "starting";
    private String error = "";
    private String eventError = "not sampled";
    private int scenario;
    private int cameraElement = ThermalScenarioPolicy.OFF;
    private int cameraUser = -1;
    private boolean offHook;
    private volatile boolean lowTempCharge;
    private boolean reverseCharge;

    ThermalBackend(Context context, Handler worker) {
        this.context = context;
        this.worker = worker;
        cameras = new CameraState(context, worker);
        appList = new MtkAppListClient(worker, this::changed);
        thermalNotifier = new MtkThermalNotifier(context.getSystemService(PowerManager.class));
        power = new MtkPowerClient(worker, this::powerDisconnected);
        gamingPower = new GamingPowerPolicy(power, new GptStateIo(
                new File(Environment.getDataSystemDirectory(), "dash-gpt-state").toPath()));
        appMode = new AppModePolicy(power);
        users = context.getSystemService(UserManager.class);
    }

    void start() {
        worker.post(() -> {
            // Recover a same-boot GPT record even if the packaged policy cannot be loaded.
            updatePower(0, 0, 0, () -> !ready);
            try {
                JSONObject root = new JSONObject(Files.readString(
                        new File("/system_ext/etc/dash-power/thermal-packages.json").toPath()));
                if (root.getInt("version") != 1) throw new IllegalStateException("Default schema");
                scenarios = ThermalScenarioPolicy.fromJson(root);
                appList.start();
                thermalNotifier.start();
                LocalServices.getService(ActivityTaskManagerInternal.class)
                        .registerResumedActivityListener(appList::changed);
                sampleLifecycle();
                watcherError = "";
                ThermalLifecycle.watch(worker, this::sampleLifecycle, e -> {
                    watcherError = "Lifecycle observer stopped: " + e;
                    Slog.e(TAG, watcherError, e);
                });
                currentUser = ActivityManager.getCurrentUser();
                ActivityTaskManager.getInstance().registerTaskStackListener(new TaskStackListener() {
                    @Override public void onTaskStackChanged() { changed(); }
                    @Override public void onTaskMovedToFront(ActivityManager.RunningTaskInfo t) {
                        changed();
                    }
                    @Override public void onTaskFocusChanged(int taskId, boolean focused) { changed(); }
                    @Override public void onTaskRemoved(int taskId) { changed(); }
                    @Override public void onTaskCreated(int taskId, ComponentName c) {
                        changed();
                    }
                    @Override public void onActivityPinned(String pkg, int userId, int taskId,
                            int stackId) { changed(); }
                    @Override public void onActivityUnpinned() { changed(); }
                });
                IntentFilter states = new IntentFilter();
                states.addAction(Intent.ACTION_SCREEN_ON);
                states.addAction(Intent.ACTION_SCREEN_OFF);
                states.addAction(Intent.ACTION_USER_PRESENT);
                states.addAction(Intent.ACTION_USER_UNLOCKED);
                states.addAction(Intent.ACTION_USER_STOPPED);
                states.addAction(Intent.ACTION_USER_REMOVED);
                states.addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED);
                states.addAction(UsbManager.ACTION_USB_PORT_CHANGED);
                context.registerReceiverAsUser(new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        if (UsbManager.ACTION_USB_PORT_CHANGED.equals(i.getAction())) {
                            // otg_enable_set() does not emit a usb power_supply uevent.
                            worker.removeCallbacks(reverseChargeRefresh);
                            worker.postDelayed(reverseChargeRefresh, 200);
                            return;
                        }
                        if (Intent.ACTION_USER_REMOVED.equals(i.getAction())
                                || Intent.ACTION_USER_STOPPED.equals(i.getAction())) {
                            int affectedUser = i.getIntExtra(Intent.EXTRA_USER_HANDLE, -1);
                            if (Intent.ACTION_USER_REMOVED.equals(i.getAction())) {
                                configs.remove(affectedUser);
                                persistenceErrors.remove(affectedUser);
                            }
                            cameras.clear(affectedUser);
                        }
                        changed();
                    }
                }, UserHandle.ALL, states, null, worker);
                IntentFilter packages = new IntentFilter(Intent.ACTION_PACKAGE_REMOVED);
                packages.addDataScheme("package");
                context.registerReceiverAsUser(new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) {
                        if (!i.getBooleanExtra(Intent.EXTRA_REPLACING, false) && i.getData() != null) {
                            int uid = i.getIntExtra(Intent.EXTRA_UID, -1);
                            if (uid >= 0) removePackage(UserHandle.getUserId(uid),
                                    i.getData().getSchemeSpecificPart());
                        }
                    }
                }, UserHandle.ALL, packages, null, worker);
                powerSupplyObserver.startObserving("SUBSYSTEM=power_supply");
                screenOn = context.getSystemService(PowerManager.class).isInteractive();
                sampleLowTempCharge();
                sampleReverseCharge();
                try {
                    cameras.start(this::changed);
                    cameraWatcherError = "";
                } catch (RuntimeException e) {
                    cameraWatcherError = e.toString();
                }
                context.getSystemService(KeyguardManager.class)
                        .addKeyguardLockedStateListener(worker::post, locked -> changed());
                // The first request, like every retry, must honor the user's enabled state.
                ready = true;
                changed();
            } catch (Exception e) {
                fail(e);
            }
        });
    }

    void switching(int userId) {
        currentUser = userId;
        changed();
    }

    void changed() {
        generation.incrementAndGet();
        worker.removeCallbacks(refresh);
        worker.post(refresh);
    }

    private void recompute() {
        if (!ready) return;
        long observed = generation.get();
        BooleanSupplier current = () -> observed == generation.get();
        int gamingProfile = 0;
        int appPid = 0;
        int appHint = 0;
        try {
            int user = currentUser;
            int appUser = -1;
            String pkg = "";
            ComponentName focused = null;
            String why = "no-focused-app";
            boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
            if (screenOn != interactive) {
                screenOn = interactive;
                sampleLowTempCharge();
            }
            if (!interactive) {
                why = "screen-off";
            } else if (context.getSystemService(KeyguardManager.class).isKeyguardLocked()) {
                why = "locked";
            } else if (!users.isUserUnlocked(user)) {
                why = "user-locked";
            } else {
                // RunningTasks puts the focused, visibility-requested leaf first on this display.
                for (ActivityManager.RunningTaskInfo task : ActivityTaskManager.getInstance()
                        .getTasks(1, false, false, Display.DEFAULT_DISPLAY)) {
                    if (!isForegroundTask(task)) continue;
                    UserInfo parent = users.getProfileParent(task.userId);
                    if (task.userId != user && (parent == null || parent.id != user)) continue;
                    if (!users.isUserUnlocked(task.userId)) continue;
                    pkg = task.topActivity.getPackageName();
                    focused = task.topActivity;
                    appUser = task.userId;
                    why = "automatic";
                }
            }
            StringBuilder eventFailures = new StringBuilder();
            if (!lowTempChargeError.isEmpty()) eventFailures.append(lowTempChargeError);
            if (!reverseChargeError.isEmpty()) {
                if (eventFailures.length() != 0) eventFailures.append("; ");
                eventFailures.append(reverseChargeError);
            }
            boolean sampledOffHook = sampleOffHook(eventFailures);
            ApplicationInfo metadata = null;
            if (appUser >= 0) {
                try {
                    metadata = context.getPackageManager().getApplicationInfoAsUser(pkg, 0, appUser);
                } catch (PackageManager.NameNotFoundException e) {
                    appendEventFailure(eventFailures, "app removed", e);
                    appUser = -1;
                    pkg = "";
                    why = "no-focused-app";
                } catch (RuntimeException e) {
                    appendEventFailure(eventFailures, "app metadata", e);
                    // Keep package-based policy without PID or camera attribution if still focused.
                    if (!stillFocused(appUser, focused)) {
                        appUser = -1;
                        pkg = "";
                        why = "no-focused-app";
                    }
                }
            }
            int camera = ThermalScenarioPolicy.OFF;
            if (cameraWatcherError.isEmpty()) {
                try {
                    camera = cameras.element(metadata);
                } catch (RuntimeException e) {
                    appendEventFailure(eventFailures, "camera", e);
                }
            } else {
                appendEventFailure(eventFailures, "camera", cameraWatcherError);
            }
            if (!current.getAsBoolean()) return;
            boolean userEnabled = config(user).enabled;
            Config appConfig = userEnabled && appUser >= 0 ? config(appUser) : null;
            boolean appEnabled = appConfig != null && appConfig.enabled;
            int override = appEnabled
                    ? appConfig.overrides.getOrDefault(pkg, ThermalProfiles.AUTO)
                    : ThermalProfiles.AUTO;
            ProfilePolicy policy = ProfilePolicy.choose(userEnabled, appUser >= 0,
                    appEnabled, override);
            String group = scenarios.group(pkg);
            // Only a classified automatic app needs a parent-mode lookup.
            boolean performance = policy.source == ProfilePolicy.Source.AUTOMATIC
                    && !"unclassified".equals(group) && config(modeUser(appUser)).performanceMode;
            ThermalRequest target = scenarios.resolve(policy, group, pkg,
                    focused == null ? null : focused.getClassName(), interactive, sampledOffHook,
                    camera, performance, lowTempCharge, reverseCharge);
            switch (policy.source) {
                case DISABLED: why = "disabled"; break;
                case PROFILE_DISABLED: why = "profile-disabled"; break;
                case FIXED: why = "override"; break;
                default: break; // Keep the host's focus or idle reason.
            }
            foregroundPackage = pkg;
            foregroundUser = appUser;
            reason = why;
            scenario = target.scenario;
            offHook = sampledOffHook;
            cameraElement = camera;
            cameraUser = camera == ThermalScenarioPolicy.OFF ? -1 : appUser;
            eventError = eventFailures.toString();
            boolean force = forceNextRequest;
            forceNextRequest = false;
            if (!requestProfile(target, force)) return;
            if (policy.allowsResources(target, requests.running(), requests.requested())) {
                // GPU follows the live request; frame hints use balanced classification.
                gamingProfile = GamingPowerPolicy.level(target.profile);
                if (metadata != null) {
                    appHint = AppModePolicy.select(
                            metadata.category == ApplicationInfo.CATEGORY_GAME,
                            scenarios.defaultProfile(group, pkg, false),
                            policy.override);
                    if (appHint != 0) appPid = appList.resumedPid(focused, metadata.uid);
                }
            }
            error = "";
        } catch (Exception e) {
            gamingProfile = 0;
            appPid = 0;
            appHint = 0;
            if (current.getAsBoolean()) fail(e);
        } finally {
            updatePower(gamingProfile, appHint, appPid, current);
        }
    }

    private boolean stillFocused(int user, ComponentName component) {
        try {
            for (ActivityManager.RunningTaskInfo task : ActivityTaskManager.getInstance()
                    .getTasks(1, false, false, Display.DEFAULT_DISPLAY)) {
                if (isForegroundTask(task) && task.userId == user
                        && component.equals(task.topActivity)) return true;
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "Cannot verify current thermal foreground", e);
        }
        return false;
    }

    private void updatePower(int profile, int hint, int pid, BooleanSupplier current) {
        if (!current.getAsBoolean()) return;
        if (powerRefresh != null) worker.removeCallbacks(powerRefresh);
        long gpu = gamingPower.update(profile, current);
        if (!current.getAsBoolean()) return;
        long app = appMode.update(hint, pid, current);
        long delay = gpu == 0 ? app : app == 0 ? gpu : Math.min(gpu, app);
        if (delay == 0 || !current.getAsBoolean()) return;
        // Foreground, PID and settings changes invalidate this generation. A lease timer
        // alone needs neither a window-manager query nor a full policy evaluation.
        powerRefresh = () -> {
            if (!current.getAsBoolean()) return;
            if (ready) sampleLifecycle();
            updatePower(profile, hint, pid, current);
        };
        worker.postDelayed(powerRefresh, delay);
    }

    private void powerDisconnected() {
        Slog.w(TAG, "MTK power disconnected");
        appMode.disconnected();
        gamingPower.disconnected();
        // connect() can discover a dead owner during an update: re-query without re-entering it.
        changed();
    }

    // Only a failed sconfig write consumes this one-shot retry. Normal fallback does not rearm it.
    private boolean requestProfile(ThermalRequest target, boolean force) {
        try {
            writeProfile(target, force);
        } catch (IOException e) {
            fail(e);
            if (requests.running() && !writeRetryConsumed) {
                writeRetryConsumed = true;
                worker.postDelayed(writeRetry, WRITE_RETRY_MS);
            }
            return false;
        }
        if (requests.running() && requests.requested() == target.profile) resetWriteRetry();
        return true;
    }

    private void retryFailedWrite() {
        sampleLifecycle();
        if (!requests.running() || !writeRetryConsumed) return;
        forceNextRequest = true;
        recompute();
    }

    private void resetWriteRetry() {
        worker.removeCallbacks(writeRetry);
        writeRetryConsumed = false;
    }

    private void fail(Exception e) {
        error = e.toString();
        reason = "error";
        Slog.e(TAG, "Thermal request failed; requesting normal", e);
        try {
            writeProfile(ThermalScenarioPolicy.NORMAL, true);
        } catch (Exception recovery) {
            error += "; normal request failed: " + recovery;
        }
    }

    static boolean isForegroundTask(ActivityManager.RunningTaskInfo task) {
        return task.isFocused && task.isVisibleRequested && task.topActivity != null;
    }

    private boolean sampleOffHook(StringBuilder failures) {
        try {
            TelephonyManager telephony = context.getSystemService(TelephonyManager.class);
            if (telephony == null) throw new IllegalStateException("telephony service absent");
            return telephony.getCallState() == TelephonyManager.CALL_STATE_OFFHOOK;
        } catch (RuntimeException e) {
            appendEventFailure(failures, "call", e);
            return false;
        }
    }

    private boolean isPowered() {
        BatteryManagerInternal battery = LocalServices.getService(BatteryManagerInternal.class);
        return battery == null || battery.isPowered(BatteryManager.BATTERY_PLUGGED_ANY);
    }

    private boolean sampleLowTempCharge() {
        StringBuilder failures = new StringBuilder();
        // Only screen-off rules 27/77 use this node. The driver logs every read at error level.
        boolean low = !screenOn && (lowTempCharge || isPowered())
                && readEventFlag(LOW_TEMP_CHARGE, failures);
        String failure = failures.toString();
        if (low == lowTempCharge && failure.equals(lowTempChargeError)) return false;
        lowTempCharge = low;
        lowTempChargeError = failure;
        return true;
    }

    private boolean sampleReverseCharge() {
        StringBuilder failures = new StringBuilder();
        boolean reverse = readEventFlag(REVERSE_CHARGE, failures);
        String failure = failures.toString();
        if (reverse == reverseCharge && failure.equals(reverseChargeError)) return false;
        reverseCharge = reverse;
        reverseChargeError = failure;
        return true;
    }

    private static boolean readEventFlag(File node, StringBuilder failures) {
        try {
            String value = Files.readString(node.toPath()).trim();
            if ("0".equals(value)) return false;
            if ("1".equals(value)) return true;
            throw new IllegalStateException("unexpected value " + value);
        } catch (Exception e) {
            appendEventFailure(failures, node.getName(), e);
            return false;
        }
    }

    private static void appendEventFailure(StringBuilder failures, String source, Exception e) {
        appendEventFailure(failures, source, e.toString());
    }

    private static void appendEventFailure(StringBuilder failures, String source, String detail) {
        if (failures.length() != 0) failures.append("; ");
        failures.append(source).append(": ").append(detail);
    }

    private long sampleLifecycle() {
        long sample = -1;
        try {
            sample = ThermalLifecycle.sample();
            lifecycleError = !ThermalLifecycle.isPresent(sample) ? "daemon property absent/inaccessible"
                    : !ThermalLifecycle.isRunning(sample) ? "daemon not running" : "";
        } catch (Exception e) {
            lifecycleError = e.toString();
        }
        // Only a live restart needs the watch-ready retries, not an already running
        // daemon when our boot-completed listener first attaches.
        if (requests.observe(sample) && ready) lifecycleChanged();
        return sample;
    }

    private void lifecycleChanged() {
        resetWriteRetry();
        forceNextRequest = false;
        for (Runnable retry : retries) {
            if (retry != null) worker.removeCallbacks(retry);
        }
        if (requests.running()) {
            long epoch = requests.epoch();
            for (int i = 0; i < retries.length; i++) {
                final int index = i;
                retries[i] = () -> {
                    sampleLifecycle();
                    if (!requests.claimRetry(epoch, index)) return;
                    // Retain the force if a concurrent policy event invalidates the query.
                    forceNextRequest = true;
                    recompute();
                };
                worker.postDelayed(retries[i], ThermalRequestState.retryDelayMillis(i));
            }
        }
        changed();
    }

    private void resync() {
        sampleLifecycle();
        requests.resync();
        lifecycleChanged();
    }

    private void writeProfile(ThermalRequest request, boolean force) throws IOException {
        int target = request.profile;
        sampleLifecycle();
        if (!requests.shouldSubmit(target, force)) return;
        long epoch = requests.epoch();
        long afterSample;
        try (FileOutputStream out = new FileOutputStream(NODE)) {
            out.write(request.encode());
        } catch (IOException e) {
            requests.failed(epoch);
            throw e;
        } finally {
            afterSample = sampleLifecycle();
        }
        if (requests.submitted(epoch, target, afterSample)) {
            Slog.i(TAG, "request=" + target + " scenario=" + scenario + " reason=" + reason
                    + " user=" + foregroundUser + " package=" + foregroundPackage);
        }
    }

    private Config config(int user) throws Exception {
        Config config = configs.get(user);
        if (config == null) {
            config = ThermalConfigStore.read(user);
            configs.put(user, config);
        }
        return config;
    }

    private void save(int user, Config config) throws Exception {
        try {
            ThermalConfigStore.write(user, config);
        } catch (IOException e) {
            configs.remove(user);
            persistenceErrors.put(user, e.toString());
            changed();
            notifyConfigurationChanged(user);
            throw e;
        }
        configs.put(user, config);
        persistenceErrors.remove(user);
        notifyConfigurationChanged(user);
    }

    private void notifyConfigurationChanged(int user) {
        if (ready) worker.post(() -> {
            try {
                context.getContentResolver().notifyChange(
                        android.net.Uri.parse(PERFORMANCE_STATE_URI), null, 0, user);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Cannot notify configuration observers", e);
            }
        });
    }

    private void enforce(int user) {
        int uid = Binder.getCallingUid();
        if (!(Build.IS_DEBUGGABLE && (uid == Process.ROOT_UID || uid == Process.SHELL_UID))) {
            context.enforceCallingOrSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS, SERVICE_NAME);
            if (context.getPackageManager().checkSignatures(Process.SYSTEM_UID, uid)
                    != PackageManager.SIGNATURE_MATCH) {
                throw new SecurityException("Platform signature required");
            }
            if (UserHandle.getUserId(uid) != user) {
                context.enforceCallingOrSelfPermission(
                        Manifest.permission.INTERACT_ACROSS_USERS_FULL, SERVICE_NAME);
            }
        }
        if (user < 0) throw new IllegalArgumentException("Concrete userId required");
    }

    private void enforcePowerKeeperCompat() {
        int uid = Binder.getCallingUid();
        PackageManager packages = context.getPackageManager();
        if (packages.checkSignatures(Process.SYSTEM_UID, uid) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("Platform signature required");
        }
        String[] names = packages.getPackagesForUid(uid);
        if (names != null) {
            for (String name : names) {
                if (POWER_KEEPER_PACKAGE.equals(name)) return;
            }
        }
        throw new SecurityException("PowerKeeper compatibility package required");
    }

    private <T> T onWorker(int user, Callable<T> operation) {
        enforce(user); // Check the Binder caller before dispatching as system_server.
        FutureTask<T> task = new FutureTask<>(() -> {
            if (users.getUserInfo(user) == null) throw new IllegalArgumentException("Unknown user");
            return operation.call();
        });
        if (worker.getLooper().isCurrentThread()) task.run();
        else if (!worker.post(task)) throw new IllegalStateException("Thermal worker unavailable");
        try {
            return task.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IllegalStateException(cause);
        } catch (InterruptedException | TimeoutException e) {
            task.cancel(false);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void installed(int user, String pkg) throws Exception {
        if (pkg == null || pkg.isEmpty()) throw new IllegalArgumentException("Package required");
        context.getPackageManager().getApplicationInfoAsUser(pkg, 0, user);
    }

    @Override public int getApiVersion() {
        enforce(UserHandle.getCallingUserId());
        return API_VERSION;
    }

    // The compact reads share permissions, config and effective mode with full diagnostics.
    @Override public Bundle getSchedulingState(int user) {
        return getSettingsState(user, true);
    }

    @Override public Bundle getPerformanceModeState(int user) {
        return getSettingsState(user, false);
    }

    private Bundle getSettingsState(int user, boolean scheduling) {
        return onWorker(user, () -> {
            Config config = config(user);
            Bundle out = new Bundle();
            putModeState(out, user, config);
            if (scheduling) {
                out.putString(ThermalServiceContract.KEY_ERROR, error);
                out.putString("persistenceError", persistenceErrors.getOrDefault(user, ""));
                putOverrides(out, config);
            }
            return out;
        });
    }

    private void putModeState(Bundle out, int user, Config config) throws Exception {
        out.putBoolean(ThermalServiceContract.KEY_READY, ready);
        out.putBoolean(ThermalServiceContract.KEY_ENABLED, config.enabled);
        out.putBoolean(ThermalServiceContract.KEY_PERFORMANCE_MODE,
                config(modeUser(user)).performanceMode);
    }

    private static void putOverrides(Bundle out, Config config) {
        Bundle overrides = new Bundle();
        config.overrides.forEach(overrides::putInt);
        out.putBundle(ThermalServiceContract.KEY_OVERRIDES, overrides);
    }

    @Override public Bundle getState(int user) {
        return onWorker(user, () -> {
            Config config = config(user);
            Bundle out = new Bundle();
            out.putInt("version", API_VERSION);
            putModeState(out, user, config);
            out.putBoolean("daemonRunning", requests.running());
            out.putLong("requestEpoch", requests.epoch());
            out.putString("lifecycleError", lifecycleError);
            out.putString("watcherError", watcherError);
            out.putString("cameraWatcherError", cameraWatcherError);
            out.putBoolean("appStateConnected", appList.isConnected());
            out.putInt("resumedActivities", appList.resumedCount());
            out.putString("appStateError", appList.error());
            out.putLong("thermalNotifySentCycles", thermalNotifier.sentCycles());
            out.putString("thermalNotifyError", thermalNotifier.error());
            int gpuProfile = gamingPower.profile();
            int appPid = appMode.requestedPid();
            int appHint = appPid == 0 ? 0 : appMode.activeHint();
            boolean appSettling = appMode.settling();
            out.putBoolean("gptRequested", gpuProfile != 0);
            out.putBoolean("gptRestorePending", gamingPower.restorePending());
            out.putString("gptError", gamingPower.error());
            out.putInt("gamingPowerProfile", gpuProfile);
            out.putInt("powerProfile", gpuProfile);
            out.putInt("dramFloorOpp", ThermalProfiles.dramFloorOpp(gpuProfile));
            out.putInt("appModeHint", appHint);
            out.putInt("appModePid", appPid);
            out.putInt("gameModePid", appHint == AppModePolicy.GAME_HINT ? appPid : 0);
            out.putBoolean("appModeSettling", appSettling);
            out.putString("appModeError", appMode.error());
            out.putBoolean("gameModeSettling", appSettling);
            out.putString("gameModeError", appMode.error());
            out.putString("persistenceError", persistenceErrors.getOrDefault(user, ""));
            out.putInt("currentUserId", currentUser);
            out.putInt("foregroundUserId", foregroundUser == user ? user : -1);
            out.putString("foregroundPackage", foregroundUser == user ? foregroundPackage : "");
            out.putInt("requestedProfile", requests.requested());
            out.putBoolean("appliedConfirmed", false);
            out.putString("reason", reason);
            out.putString(ThermalServiceContract.KEY_ERROR, error);
            out.putString("eventError", eventError);
            out.putInt("scenarioId", scenario);
            out.putInt("cameraElement", cameraUser == user
                    ? cameraElement : ThermalScenarioPolicy.OFF);
            out.putInt("cameraUserId", cameraUser == user ? cameraUser : -1);
            out.putBoolean("offHook", offHook);
            out.putBoolean("lowTempCharge", lowTempCharge);
            out.putBoolean("reverseCharge", reverseCharge);
            out.putIntArray("selectableProfiles", ThermalProfiles.selectableIds());
            putOverrides(out, config);
            return out;
        });
    }

    @Override public Bundle getAppPolicy(int user, String pkg) {
        return onWorker(user, () -> {
            installed(user, pkg);
            Config config = config(user);
            int override = config.overrides.getOrDefault(pkg, ThermalProfiles.AUTO);
            Bundle out = new Bundle();
            String group = scenarios.group(pkg);
            int defaultProfile = scenarios.defaultProfile(group, pkg,
                    config(modeUser(user)).performanceMode);
            out.putInt("defaultProfile", defaultProfile);
            out.putInt(ThermalServiceContract.KEY_OVERRIDE_PROFILE, override);
            out.putInt(ThermalServiceContract.KEY_SELECTED_PROFILE, override == ThermalProfiles.AUTO
                    ? defaultProfile : override);
            out.putString(ThermalServiceContract.KEY_STOCK_GROUP, group);
            return out;
        });
    }

    // Managed-profile apps follow their parent user's mode; their app overrides stay separate.
    private int modeUser(int user) {
        UserInfo parent = users.getProfileParent(user);
        return parent == null ? user : parent.id;
    }

    @Override public void setPerformanceMode(int user, boolean enabled) {
        onWorker(user, () -> {
            if (modeUser(user) != user) throw new IllegalArgumentException("Use parent user mode");
            Config updated = config(user).copy();
            updated.performanceMode = enabled;
            save(user, updated);
            changed();
            return null;
        });
    }

    @Override public void notifyCameraRecordState(
            boolean recording, int quality, int fps) {
        enforcePowerKeeperCompat();
        int user = UserHandle.getCallingUserId();
        worker.post(() -> {
            try {
                cameras.record(user, recording, quality, fps);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Cannot attribute camera recording", e);
            }
            changed();
        });
    }

    @Override public void setAppProfile(int user, String pkg, int id) {
        onWorker(user, () -> {
            if (!ThermalProfiles.selectable(id)) {
                throw new IllegalArgumentException("Unsupported profile");
            }
            installed(user, pkg);
            Config updated = config(user).copy();
            ProfilePolicy.setOverride(updated.overrides, pkg, id);
            save(user, updated);
            changed();
            return null;
        });
    }

    @Override public void setEnabled(int user, boolean enabled) {
        onWorker(user, () -> {
            Config updated = config(user).copy();
            updated.enabled = enabled;
            save(user, updated);
            changed();
            return null;
        });
    }

    private void removePackage(int user, String pkg) {
        try {
            Config previous = config(user);
            if (!previous.overrides.containsKey(pkg)) return;
            Config updated = previous.copy();
            updated.overrides.remove(pkg);
            save(user, updated);
            changed();
        } catch (Exception e) {
            Slog.e(TAG, "Cannot remove package override", e);
        }
    }

    @Override protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        context.enforceCallingOrSelfPermission(Manifest.permission.DUMP, SERVICE_NAME);
        pw.println(getState(currentUser));
    }

    private int powerCommand(Callable<Integer> command, boolean acquire) throws Exception {
        final AtomicInteger token = new AtomicInteger();
        final FutureTask<Integer> task = new FutureTask<>(() -> {
            int result = command.call();
            token.set(result);
            return result;
        });
        if (!worker.post(task)) throw new IllegalStateException("Thermal worker unavailable");
        try {
            return task.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            task.cancel(false);
            // A timed-out Binder call may still finish. Cleanup runs after it on the same worker.
            if (acquire) worker.post(() -> {
                try { power.release(token.get()); }
                catch (Exception failure) { Slog.w(TAG, "Power request cleanup failed", failure); }
            });
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw e;
        }
    }

    @Override public void onShellCommand(FileDescriptor in, FileDescriptor out, FileDescriptor err,
            String[] args, ShellCallback callback, ResultReceiver receiver) {
        int uid = Binder.getCallingUid();
        if (!Build.IS_DEBUGGABLE || (uid != Process.ROOT_UID && uid != Process.SHELL_UID)) {
            throw new SecurityException("Debug shell only");
        }
        new ShellCommand() {
            @Override public int onCommand(String cmd) {
                if (cmd == null) return handleDefaultCommands(cmd);
                try {
                    switch (cmd) {
                        case "status": getOutPrintWriter().println(getState(currentUser)); return 0;
                        case "get": {
                            int user = Integer.parseInt(getNextArgRequired());
                            getOutPrintWriter().println(getAppPolicy(user, getNextArgRequired()));
                            return 0;
                        }
                        case "set": {
                            int user = Integer.parseInt(getNextArgRequired());
                            String pkg = getNextArgRequired();
                            setAppProfile(user, pkg, Integer.parseInt(getNextArgRequired()));
                            return 0;
                        }
                        case "enable": {
                            int user = Integer.parseInt(getNextArgRequired());
                            String value = getNextArgRequired();
                            if (!value.equals("true") && !value.equals("false")) {
                                throw new IllegalArgumentException("true or false required");
                            }
                            setEnabled(user, Boolean.parseBoolean(value));
                            return 0;
                        }
                        case "resync":
                            worker.post(ThermalBackend.this::resync);
                            return 0;
                        case "perf-acquire": {
                            int duration = Integer.parseInt(getNextArgRequired());
                            String[] args = peekRemainingArgs();
                            int[] resources = new int[args.length];
                            for (int i = 0; i < args.length; ++i) {
                                resources[i] = Integer.decode(args[i]);
                            }
                            int token = powerCommand(() -> power.acquireResources(
                                    0, duration, resources), true);
                            if (token <= 0) throw new IllegalStateException(
                                    "MTK PowerHAL rejected request: " + token);
                            getOutPrintWriter().println(token);
                            return 0;
                        }
                        case "perf-release": {
                            int token = Integer.parseInt(getNextArgRequired());
                            if (token <= 0) throw new IllegalArgumentException("Positive token required");
                            powerCommand(() -> { power.release(token); return 0; }, false);
                            return 0;
                        }
                        default: return handleDefaultCommands(cmd);
                    }
                } catch (Exception e) {
                    getErrPrintWriter().println(e);
                    return -1;
                }
            }
            @Override public void onHelp() {
                getOutPrintWriter().println("status | get USER PACKAGE | set USER PACKAGE ID\n"
                        + "enable USER true|false | resync\n"
                        + "perf-acquire DURATION_MS RESOURCE VALUE [RESOURCE VALUE...]\n"
                        + "perf-release TOKEN (debug only; requests expire automatically)\n"
                        + "ID: " + ThermalProfiles.help()
                        + ". Writes acknowledge saved config, not actuation.");
            }
        }.exec(this, in, out, err, args, callback, receiver);
    }
}
